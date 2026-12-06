package com.scalar.db.frontend.postgres;

import com.scalar.db.api.ConditionalExpression;
import com.scalar.db.api.TableMetadata;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;

/**
 * Rule-based rewrites of a {@link LogicalPlan}, applied in order. Each rule moves conjuncts from
 * the WHERE clause or a join's ON clause into something cheaper: a ScalarDB condition, a keyed
 * lookup of one table per outer row, or a hash-join key.
 */
final class Optimizer {
  private Optimizer() {}

  static void optimize(LogicalPlan plan) {
    factorOr(plan);
    reorderJoins(plan);
    pushDownConditions(plan);
    orToInList(plan);
    inListLookups(plan);
    keyedLookups(plan);
    lateConditions(plan);
    pushDownOr(plan);
    hashJoins(plan);
  }

  /**
   * Inner joins of three or more sources are put in an order where each source is joined by an
   * equality to the ones before it, when the written order would join one with no condition (a
   * cross product) although a later one could join: {@code FROM item, supplier, stock WHERE i_id =
   * s_i_id AND su_suppkey = f(s_*)} runs as item, stock, supplier. Greedy, in FROM order: the next
   * source is the first remaining one an equality connects; with none, the first remaining one. The
   * written order is kept if some table gets a worse read in the new order ({@link #readLevel} from
   * the sources before it) and every source it crosses but the new order joins by an equality is a
   * non-table source or has its own filter, which suggests few rows: {@code FROM warehouse w, item
   * i, stock s WHERE i.i_id < 3 AND s.s_w_id = w.w_id AND s.s_i_id = i.i_id} crosses two small
   * inputs to Get stock by its full key, which the greedy order (w, s, i) would turn into a Scan of
   * the warehouse's stock. CH-benCHmark Q3 crosses customer with all of new_order to Get oorder,
   * and runs far faster reordered. All ON conjuncts move to the WHERE list, which is equivalent for
   * inner joins.
   */
  static void reorderJoins(LogicalPlan plan) {
    List<LogicalPlan.Source> sources = plan.sources;
    if (sources.size() < 3) {
      return;
    }
    for (LogicalPlan.Join join : plan.joins) {
      if (join.kind != LogicalPlan.Join.Kind.INNER) {
        return;
      }
    }
    for (LogicalPlan.Source s : sources) {
      if (s.lateral || !s.merged.isEmpty()) {
        return; // LATERAL and USING depend on the sources before them
      }
    }
    List<Expression> conjuncts = new ArrayList<>(plan.where);
    for (LogicalPlan.Join join : plan.joins) {
      conjuncts.addAll(join.on);
    }
    List<LogicalPlan.Source> placed = new ArrayList<>();
    List<LogicalPlan.Source> remaining = new ArrayList<>(sources);
    placed.add(remaining.remove(0));
    boolean changed = false;
    while (!remaining.isEmpty()) {
      LogicalPlan.Source next = remaining.get(0);
      for (LogicalPlan.Source r : remaining) {
        if (connects(r, placed, conjuncts, plan)) {
          next = r;
          break;
        }
      }
      changed |= next != remaining.get(0);
      remaining.remove(next);
      placed.add(next);
    }
    if (!changed) {
      return;
    }
    boolean worse = false;
    boolean crossesFiltered = true;
    for (int i = 1; i < sources.size(); i++) {
      LogicalPlan.Source s = sources.get(i);
      worse |=
          s.isTable()
              && readLevel(s, bound(s, placed.subList(0, placed.indexOf(s)), conjuncts, plan))
                  < readLevel(s, bound(s, sources.subList(0, i), conjuncts, plan));
      // a cross product the new order removes; one no order can avoid says nothing about size
      if (!connects(s, sources.subList(0, i), conjuncts, plan)
          && connects(s, placed.subList(0, placed.indexOf(s)), conjuncts, plan)) {
        crossesFiltered &= filtered(s, conjuncts, plan);
      }
    }
    // ponytail: with no table statistics, a filter on every crossed table (or a non-table source)
    // stands for "the cross product is small"; row estimates would decide this properly
    if (worse && crossesFiltered) {
      return; // the written order reads a table by more of its key, over small cross products
    }
    sources.clear();
    sources.addAll(placed);
    for (LogicalPlan.Join join : plan.joins) {
      plan.where.addAll(join.on);
      join.on.clear();
    }
  }

  /**
   * True if {@code s} is likely small: a VALUES list, function or derived table (small by intent,
   * or filtered inside), or a table with a condition on it alone, a subquery's included.
   */
  private static boolean filtered(
      LogicalPlan.Source s, List<Expression> conjuncts, LogicalPlan plan) {
    if (!s.isTable()) {
      return true;
    }
    for (Expression c : conjuncts) {
      if (localSources(c, plan).equals(Collections.singleton(s))) {
        return true;
      }
    }
    return false;
  }

  /** The columns of {@code s} that equalities bind to constants or to the {@code before} ones. */
  private static Set<String> bound(
      LogicalPlan.Source s,
      List<LogicalPlan.Source> before,
      List<Expression> conjuncts,
      LogicalPlan plan) {
    Set<String> columns = new HashSet<>();
    for (Expression c : conjuncts) {
      if (!(c instanceof EqualsTo) || !QueryParser.subselects(c).isEmpty()) {
        continue;
      }
      Expression[] sides = {
        ((EqualsTo) c).getLeftExpression(), ((EqualsTo) c).getRightExpression()
      };
      for (int i = 0; i < 2; i++) {
        if (QueryParser.isColumn(sides[i])
            && s.qualifier.equals(qualifierOf(sides[i]))
            && before.containsAll(localSources(sides[1 - i], plan))) {
          columns.add(QueryParser.columnName(sides[i]));
        }
      }
    }
    return columns;
  }

  /** 2 if {@code bound} covers the primary key (a Get), 1 if a keyed Scan, 0 if neither. */
  private static int readLevel(LogicalPlan.Source s, Set<String> bound) {
    TableMetadata metadata = s.table().metadata;
    if (bound.containsAll(metadata.getPartitionKeyNames())
        && bound.containsAll(metadata.getClusteringKeyNames())) {
      return 2;
    }
    return keyed(s, bound) ? 1 : 0;
  }

  /** True if an equality ties a column expression of {@code r} alone to the {@code placed} ones. */
  private static boolean connects(
      LogicalPlan.Source r,
      List<LogicalPlan.Source> placed,
      List<Expression> conjuncts,
      LogicalPlan plan) {
    for (Expression c : conjuncts) {
      if (!(c instanceof EqualsTo) || !QueryParser.subselects(c).isEmpty()) {
        continue;
      }
      Set<LogicalPlan.Source> a = localSources(((EqualsTo) c).getLeftExpression(), plan);
      Set<LogicalPlan.Source> b = localSources(((EqualsTo) c).getRightExpression(), plan);
      if (a.equals(Collections.singleton(r)) && !b.isEmpty() && placed.containsAll(b)
          || b.equals(Collections.singleton(r)) && !a.isEmpty() && placed.containsAll(a)) {
        return true;
      }
    }
    return false;
  }

  /**
   * {@code c = 1 OR c = 2} on one column becomes {@code c IN (1, 2)}, which can be a keyed read.
   */
  static void orToInList(LogicalPlan plan) {
    for (int i = 0; i < plan.where.size(); i++) {
      Expression c = plan.where.get(i);
      if (!(c instanceof OrExpression)) {
        continue;
      }
      Expression column = null;
      List<Expression> values = new ArrayList<>();
      for (Expression d : disjuncts(c)) {
        if (!(d instanceof EqualsTo)
            || !QueryParser.isColumn(((EqualsTo) d).getLeftExpression())
            || !QueryParser.isLiteral(((EqualsTo) d).getRightExpression())
            || QueryParser.isNull(((EqualsTo) d).getRightExpression())) {
          column = null;
          break;
        }
        Expression left = ((EqualsTo) d).getLeftExpression();
        if (column == null) {
          column = left;
        } else if (!sameColumn(column, left)) {
          column = null;
          break;
        }
        values.add(((EqualsTo) d).getRightExpression());
      }
      if (column != null) {
        plan.where.set(i, new InExpression(column, new ExpressionList<>(values)));
      }
    }
  }

  /**
   * {@code t.k IN (v1, v2, ...)} on a key column of a table becomes a join with a Values source of
   * the distinct values, which {@link #keyedLookups} then turns into one keyed read per value.
   */
  static void inListLookups(LogicalPlan plan) {
    int lists = 0;
    for (int i = 0; i < plan.where.size(); i++) {
      if (!(plan.where.get(i) instanceof InExpression)) {
        continue;
      }
      InExpression in = (InExpression) plan.where.get(i);
      if (in.isNot()
          || !QueryParser.isColumn(in.getLeftExpression())
          || !(in.getRightExpression() instanceof ExpressionList)
          || in.getRightExpression() instanceof net.sf.jsqlparser.statement.select.Select) {
        continue;
      }
      Set<LogicalPlan.Source> refs = localSources(in.getLeftExpression(), plan);
      LogicalPlan.Source s = refs.size() == 1 ? refs.iterator().next() : null;
      String column = QueryParser.columnName(in.getLeftExpression());
      if (s == null
          || !s.isTable()
          || plan.nullable(s)
          || !keyed(s, Collections.singleton(column))) {
        continue;
      }
      int position = plan.sources.indexOf(s);
      boolean extended = false; // a RIGHT/FULL JOIN after the list would null its value
      for (int j = Math.max(position - 1, 0); j < plan.joins.size(); j++) {
        extended |= plan.joins.get(j).rightOuter();
      }
      if (extended) {
        continue; // the IN stays a WHERE condition, evaluated after the join
      }
      Set<Object> values = new LinkedHashSet<>();
      boolean literals = true;
      for (Expression e : (ExpressionList<?>) in.getRightExpression()) {
        if (!QueryParser.isLiteral(e)) {
          literals = false;
          break;
        }
        QueryParser.embed(e); // the value becomes part of the plan
        Object v =
            Evaluator.eval(
                e, Collections.<Map<String, Object>>emptyList(), QueryParser.literalContext());
        if (v != null) {
          values.add(v); // NULL never matches, and duplicates would duplicate rows
        }
      }
      if (!literals) {
        continue;
      }
      lists++;
      String qualifier = "$in" + lists;
      LogicalPlan.Source list =
          new LogicalPlan.Source(qualifier, Collections.singletonList("v"), null, null);
      list.catalogTable = "Values IN " + values.toString().replace('[', '(').replace(']', ')');
      list.catalogRows = new ArrayList<>();
      for (Object v : values) {
        list.catalogRows.add(Collections.singletonMap(qualifier + ".v", v));
      }
      plan.sources.add(position, list);
      plan.joins.add(Math.max(position - 1, 0), new LogicalPlan.Join(LogicalPlan.Join.Kind.INNER));
      Column value = new Column(new Table(qualifier), "v");
      plan.where.set(i, new EqualsTo(in.getLeftExpression(), value));
    }
  }

  /**
   * An OR whose branches are all {@code column op literal} conditions on one table becomes part of
   * that table's read, as ScalarDB's OR of ANDs.
   */
  static void pushDownOr(LogicalPlan plan) {
    for (Iterator<Expression> it = plan.where.iterator(); it.hasNext(); ) {
      Expression c = it.next();
      Set<LogicalPlan.Source> refs = localSources(c, plan);
      LogicalPlan.Source only = refs.size() == 1 ? refs.iterator().next() : null;
      if (only == null || !only.isTable() || plan.nullable(only) || refersOutside(c, plan)) {
        continue;
      }
      List<List<ConditionalExpression>> terms = orTerms(c, only.table());
      if (terms != null) {
        only.pushedOr.add(terms);
        it.remove();
      }
    }
    for (int i = 0; i < plan.joins.size(); i++) {
      LogicalPlan.Source right = plan.sources.get(i + 1);
      for (Iterator<Expression> it = plan.joins.get(i).on.iterator(); it.hasNext(); ) {
        Expression c = it.next();
        Set<LogicalPlan.Source> refs = localSources(c, plan);
        if (refs.size() != 1
            || !refs.contains(right)
            || !right.isTable()
            || plan.joins.get(i).rightOuter() // RIGHT/FULL keep this side's unmatched rows
            || refersOutside(c, plan)) {
          continue;
        }
        List<List<ConditionalExpression>> terms = orTerms(c, right.table());
        if (terms != null) {
          right.pushedOr.add(terms);
          it.remove();
        }
      }
    }
  }

  /** True if a column of {@code e} belongs to no source of the plan: a correlated reference. */
  private static boolean refersOutside(Expression e, LogicalPlan plan) {
    for (Column c : QueryParser.columnRefs(e)) {
      String qualifier = qualifierOf(c);
      boolean local = false;
      for (LogicalPlan.Source s : plan.sources) {
        local |= s.qualifier.equals(qualifier);
      }
      if (!local) {
        return true;
      }
    }
    return false;
  }

  /** The OR's alternatives as ScalarDB conditions, or null if any leaf cannot be pushed down. */
  @Nullable private static List<List<ConditionalExpression>> orTerms(Expression c, QueryParser.Target t) {
    if (!(c instanceof OrExpression) || !QueryParser.subselects(c).isEmpty()) {
      return null;
    }
    List<List<ConditionalExpression>> terms = new ArrayList<>();
    for (Expression d : disjuncts(c)) {
      List<ConditionalExpression> term = new ArrayList<>();
      for (Expression leaf : QueryParser.conjuncts(d)) {
        ConditionalExpression p = QueryParser.pushable(leaf, t);
        if (p == null) {
          return null;
        }
        term.add(p);
      }
      terms.add(term);
    }
    return terms;
  }

  /**
   * A conjunct every branch of an OR has moves out of it: {@code (a AND x) OR (a AND y)} is {@code
   * a AND (x OR y)}, which holds in three-valued logic too. A join condition repeated in each
   * branch (CH-benCHmark Q19) then joins the tables instead of filtering their cross product. A
   * branch left with nothing makes the OR true, so it goes. Conjuncts are compared by their text,
   * and one calling a volatile function stays, since each branch would call it.
   */
  static void factorOr(LogicalPlan plan) {
    for (int i = 0; i < plan.where.size(); i++) {
      List<Expression> branches = disjuncts(plan.where.get(i));
      if (branches.size() < 2) {
        continue;
      }
      List<List<Expression>> terms = new ArrayList<>();
      for (Expression b : branches) {
        terms.add(QueryParser.conjuncts(b));
      }
      Map<String, Expression> common = new LinkedHashMap<>();
      for (Expression c : terms.get(0)) {
        String text = c.toString();
        if (!QueryParser.callsVolatile(c)
            && terms.stream().allMatch(t -> t.stream().anyMatch(x -> x.toString().equals(text)))) {
          common.putIfAbsent(text, c);
        }
      }
      if (common.isEmpty()) {
        continue;
      }
      Expression rest = null;
      for (List<Expression> t : terms) {
        Expression and = null;
        for (Expression x : t) {
          if (!common.containsKey(x.toString())) {
            x = x instanceof OrExpression ? new ParenthesedExpressionList<>(x) : x;
            and = and == null ? x : new AndExpression(and, x);
          }
        }
        if (and == null) { // this branch is just the common part
          rest = null;
          break;
        }
        rest = rest == null ? and : new OrExpression(rest, and);
      }
      plan.where.remove(i);
      plan.where.addAll(i, common.values());
      i += common.size() - 1;
      if (rest != null) {
        plan.where.add(++i, rest);
      }
    }
  }

  private static List<Expression> disjuncts(Expression e) {
    List<Expression> out = new ArrayList<>();
    e = QueryParser.unwrap(e);
    if (e instanceof OrExpression) {
      out.addAll(disjuncts(((OrExpression) e).getLeftExpression()));
      out.addAll(disjuncts(((OrExpression) e).getRightExpression()));
    } else {
      out.add(e);
    }
    return out;
  }

  private static boolean sameColumn(Expression a, Expression b) {
    return qualifierOf(a).equals(qualifierOf(b))
        && QueryParser.columnName(a).equals(QueryParser.columnName(b));
  }

  /**
   * A conjunct of the form {@code column op literal} on one ScalarDB table becomes a condition of
   * that table's read. WHERE conjuncts on the right side of a LEFT JOIN stay where they are, since
   * they apply after the null extension; ON conjuncts on that side are fine unless the join also
   * preserves that side (RIGHT, FULL).
   */
  static void pushDownConditions(LogicalPlan plan) {
    for (Iterator<Expression> it = plan.where.iterator(); it.hasNext(); ) {
      Expression c = it.next();
      Set<LogicalPlan.Source> refs = localSources(c, plan);
      LogicalPlan.Source only = refs.size() == 1 ? refs.iterator().next() : null;
      ConditionalExpression p =
          only != null
                  && only.isTable()
                  && !plan.nullable(only)
                  && QueryParser.subselects(c).isEmpty()
                  && !QueryParser.containsParameter(c) // bound later, see lateConditions
              ? QueryParser.pushable(c, only.table())
              : null;
      if (p != null && only != null) {
        only.pushed.add(p);
        it.remove();
      }
    }
    for (int i = 0; i < plan.joins.size(); i++) {
      LogicalPlan.Source right = plan.sources.get(i + 1);
      for (Iterator<Expression> it = plan.joins.get(i).on.iterator(); it.hasNext(); ) {
        Expression c = it.next();
        Set<LogicalPlan.Source> refs = localSources(c, plan);
        ConditionalExpression p =
            refs.size() == 1
                    && refs.contains(right)
                    && right.isTable()
                    && !plan.joins.get(i).rightOuter() // RIGHT/FULL keep this side's unmatched rows
                    && QueryParser.subselects(c).isEmpty()
                ? QueryParser.pushable(c, right.table())
                : null;
        if (p != null) {
          right.pushed.add(p);
          it.remove();
        }
      }
    }
  }

  /**
   * A {@code column op $n} conjunct on a table becomes a condition of its read, built when the plan
   * is opened with the placeholder's value, so the plan can be reused with other values. Only reads
   * that are issued at open time qualify: the first source, and keyed lookups.
   */
  static void lateConditions(LogicalPlan plan) {
    for (Iterator<Expression> it = plan.where.iterator(); it.hasNext(); ) {
      Expression c = it.next();
      boolean constant =
          c instanceof net.sf.jsqlparser.expression.operators.relational.ComparisonOperator
              && QueryParser.isColumn(
                  ((net.sf.jsqlparser.expression.operators.relational.ComparisonOperator) c)
                      .getLeftExpression())
              && QueryParser.isConstant(
                  ((net.sf.jsqlparser.expression.operators.relational.ComparisonOperator) c)
                      .getRightExpression());
      if ((!QueryParser.containsParameter(c) && !constant)
          || !QueryParser.subselects(c).isEmpty()) {
        continue;
      }
      Set<LogicalPlan.Source> refs = localSources(c, plan);
      LogicalPlan.Source only = refs.size() == 1 ? refs.iterator().next() : null;
      if (only == null
          || !only.isTable()
          || plan.nullable(only)
          || (plan.sources.indexOf(only) != 0 && only.lookupParams == null)
          || QueryParser.pushable(c, only.table(), null, QueryParser.literalContext()) == null) {
        continue;
      }
      only.pushedLate.add(c);
      it.remove();
    }
  }

  /**
   * A table whose partition key (or a secondary index) is bound by equalities to earlier tables, or
   * to the enclosing query, is read once per outer row instead of being scanned whole.
   */
  static void keyedLookups(LogicalPlan plan) {
    List<LogicalPlan.Source> sources = plan.sources;
    for (int i = 0; i < sources.size(); i++) {
      LogicalPlan.Source s = sources.get(i);
      if (!s.isTable()) {
        continue;
      }
      LogicalPlan.Join join = i == 0 ? null : plan.joins.get(i - 1);
      if (join != null && join.rightOuter()) {
        continue; // a lookup never sees the right rows that match nothing
      }
      List<Expression> pool = new ArrayList<>();
      if (join != null) {
        pool.addAll(join.on);
      }
      if ((join == null || join.kind == LogicalPlan.Join.Kind.INNER) && !plan.nullable(s)) {
        pool.addAll(plan.where);
      }
      Map<String, Expression> params = new LinkedHashMap<>();
      List<Expression> used = new ArrayList<>();
      for (Expression c : pool) {
        if (!(c instanceof EqualsTo)) {
          continue;
        }
        EqualsTo eq = (EqualsTo) c;
        String column = null;
        Expression other = null;
        if (QueryParser.isColumn(eq.getLeftExpression())
            && s.qualifier.equals(qualifierOf(eq.getLeftExpression()))) {
          column = QueryParser.columnName(eq.getLeftExpression());
          other = eq.getRightExpression();
        } else if (QueryParser.isColumn(eq.getRightExpression())
            && s.qualifier.equals(qualifierOf(eq.getRightExpression()))) {
          column = QueryParser.columnName(eq.getRightExpression());
          other = eq.getLeftExpression();
        }
        if (column == null
            || other == null
            || params.containsKey(column)
            // an encrypted column is compared in memory, as QueryParser.pushable says
            || s.table().metadata.getEncryptedColumnNames().contains(column)
            || !QueryParser.subselects(other).isEmpty()
            || !refersOnlyToEarlier(other, sources, i)) {
          continue;
        }
        params.put(column, other);
        used.add(c);
      }
      if (params.isEmpty() || !keyed(s, params.keySet())) {
        continue;
      }
      s.lookupParams = params;
      plan.where.removeAll(used);
      if (join != null) {
        join.on.removeAll(used);
      }
    }
  }

  /**
   * An equality between a table and the tables before it (or the enclosing query) that could not
   * become a keyed lookup drives a hash join instead of a nested loop.
   */
  static void hashJoins(LogicalPlan plan) {
    List<LogicalPlan.Source> sources = plan.sources;
    for (int i = 1; i < sources.size(); i++) {
      LogicalPlan.Source s = sources.get(i);
      if (s.lookupParams != null || s.lateral) {
        continue; // a lateral subquery is re-run per left row, never hashed once
      }
      LogicalPlan.Join join = plan.joins.get(i - 1);
      List<Expression> pool = new ArrayList<>(join.on);
      // not under a later RIGHT/FULL JOIN: its null-extended rows must still meet the WHERE
      if (join.kind == LogicalPlan.Join.Kind.INNER && !plan.nullable(s)) {
        pool.addAll(plan.where);
      }
      List<Expression> used = new ArrayList<>();
      for (Expression c : pool) {
        if (!(c instanceof EqualsTo) || !QueryParser.subselects(c).isEmpty()) {
          continue;
        }
        Expression a = ((EqualsTo) c).getLeftExpression();
        Expression b = ((EqualsTo) c).getRightExpression();
        Set<Integer> refsA = localRefs(a, sources);
        Set<Integer> refsB = localRefs(b, sources);
        Expression mine = null;
        Expression theirs = null;
        if (refsA.equals(Collections.singleton(i)) && earlierOnly(refsB, i)) {
          mine = a;
          theirs = b;
        } else if (refsB.equals(Collections.singleton(i)) && earlierOnly(refsA, i)) {
          mine = b;
          theirs = a;
        }
        if (mine == null) {
          continue;
        }
        join.hashRight.add(mine);
        join.hashLeft.add(theirs);
        used.add(c);
      }
      plan.where.removeAll(used);
      join.on.removeAll(used);
    }
  }

  /** The sources of this plan that {@code e} refers to, in order of reference. */
  static Set<LogicalPlan.Source> localSources(Expression e, LogicalPlan plan) {
    Set<LogicalPlan.Source> refs = new LinkedHashSet<>();
    for (Column c : QueryParser.columnRefs(e)) {
      String qualifier = qualifierOf(c);
      for (LogicalPlan.Source s : plan.sources) {
        if (s.qualifier.equals(qualifier)) {
          refs.add(s);
        }
      }
    }
    return refs;
  }

  private static String qualifierOf(Expression column) {
    Table table = ((Column) column).getTable();
    return table == null ? "" : QueryParser.unquote(table.getName());
  }

  /**
   * True if every column of {@code e} belongs to a source before {@code index} or to an outer
   * query.
   */
  private static boolean refersOnlyToEarlier(
      Expression e, List<LogicalPlan.Source> sources, int index) {
    for (Column c : QueryParser.columnRefs(e)) {
      String qualifier = qualifierOf(c);
      for (int i = index; i < sources.size(); i++) {
        if (sources.get(i).qualifier.equals(qualifier)) {
          return false;
        }
      }
    }
    return true;
  }

  /** The positions of the sources that {@code e} refers to. */
  private static Set<Integer> localRefs(Expression e, List<LogicalPlan.Source> sources) {
    Set<Integer> refs = new HashSet<>();
    for (Column c : QueryParser.columnRefs(e)) {
      String qualifier = qualifierOf(c);
      for (int i = 0; i < sources.size(); i++) {
        if (sources.get(i).qualifier.equals(qualifier)) {
          refs.add(i);
        }
      }
    }
    return refs;
  }

  /** True if the refs name at least one earlier source and none at or after {@code index}. */
  private static boolean earlierOnly(Set<Integer> refs, int index) {
    if (refs.isEmpty()) {
      return false;
    }
    for (int r : refs) {
      if (r >= index) {
        return false;
      }
    }
    return true;
  }

  /** True if binding {@code columns} (plus the literal '=' conditions) gives a keyed read. */
  private static boolean keyed(LogicalPlan.Source s, Set<String> columns) {
    TableMetadata metadata = s.table().metadata;
    Set<String> bound = new HashSet<>(columns);
    for (ConditionalExpression c : s.pushed) {
      if (c.getOperator() == ConditionalExpression.Operator.EQ) {
        bound.add(c.getColumn().getName());
      }
    }
    if (bound.containsAll(metadata.getPartitionKeyNames())) {
      return true;
    }
    for (String index : metadata.getSecondaryIndexNames()) {
      if (columns.contains(index)) {
        return true;
      }
    }
    return false;
  }
}
