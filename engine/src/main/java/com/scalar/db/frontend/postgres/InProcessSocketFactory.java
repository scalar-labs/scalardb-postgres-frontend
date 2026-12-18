package com.scalar.db.frontend.postgres;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.SocketFactory;

/**
 * Connects pgJDBC to a {@link PostgresServer} in the same process, without a TCP port (#47).
 * Register the server under a name, then name this class and the server in the JDBC URL:
 *
 * <pre>{@code
 * PostgresServer server = new PostgresServer(manager, admin);
 * InProcessSocketFactory.register("app", server);
 * DriverManager.getConnection("jdbc:postgresql://localhost/ns"
 *     + "?socketFactory=com.scalar.db.frontend.postgres.InProcessSocketFactory"
 *     + "&inProcessServer=app");
 * }</pre>
 *
 * The host and port in the URL are not used. Closing the server ends its registration.
 */
public final class InProcessSocketFactory extends SocketFactory {
  /** The connection property that names the registered server. */
  public static final String SERVER_PROPERTY = "inProcessServer";

  private static final Map<String, PostgresServer> SERVERS = new ConcurrentHashMap<>();

  private final String name;

  /**
   * The factory pgJDBC creates for a connection, given its connection properties.
   *
   * @param properties the connection properties, which name the server
   */
  public InProcessSocketFactory(Properties properties) {
    String server = properties.getProperty(SERVER_PROPERTY);
    if (server == null) {
      throw new IllegalArgumentException(
          "Name the server with the " + SERVER_PROPERTY + " connection property");
    }
    this.name = server;
  }

  /**
   * Makes {@code server} reachable as {@code name}, replacing any server registered so before.
   *
   * @param name the name connections give in the {@value #SERVER_PROPERTY} property
   * @param server the server
   */
  public static void register(String name, PostgresServer server) {
    SERVERS.put(name, server);
  }

  /**
   * Ends the registration of {@code name}.
   *
   * @param name the name
   */
  public static void unregister(String name) {
    SERVERS.remove(name);
  }

  static void unregister(PostgresServer server) {
    SERVERS.values().removeIf(s -> s == server);
  }

  @Override
  public Socket createSocket() throws IOException {
    PostgresServer server = SERVERS.get(name);
    if (server == null) {
      throw new SocketException("No PostgresServer is registered as " + name);
    }
    return server.connect();
  }

  @Override
  public Socket createSocket(String host, int port) throws IOException {
    return createSocket();
  }

  @Override
  public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
      throws IOException {
    return createSocket();
  }

  @Override
  public Socket createSocket(InetAddress host, int port) throws IOException {
    return createSocket();
  }

  @Override
  public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
      throws IOException {
    return createSocket();
  }
}
