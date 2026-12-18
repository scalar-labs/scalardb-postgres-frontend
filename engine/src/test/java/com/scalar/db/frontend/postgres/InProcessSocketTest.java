package com.scalar.db.frontend.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import org.junit.jupiter.api.Test;

public class InProcessSocketTest {
  @Test
  public void pair_ShouldCarryBytesBothWaysThroughAFullBuffer() throws Exception {
    InProcessSocket[] pair = InProcessSocket.pair();
    byte[] big = new byte[200_000]; // more than the buffer: the writer waits for the reader
    for (int i = 0; i < big.length; i++) {
      big[i] = (byte) i;
    }
    Thread writer =
        new Thread(
            () -> {
              try {
                pair[0].getOutputStream().write(big);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    writer.start();
    byte[] read = new byte[big.length];
    InputStream in = pair[1].getInputStream();
    for (int n = 0; n < read.length; ) {
      n += in.read(read, n, read.length - n);
    }
    writer.join();
    assertThat(read).isEqualTo(big);
    pair[1].getOutputStream().write(7);
    assertThat(pair[0].getInputStream().read()).isEqualTo(7);
  }

  @Test
  public void read_ShouldTimeOutAndCloseShouldEndBothWays() throws Exception {
    InProcessSocket[] pair = InProcessSocket.pair();
    pair[0].setSoTimeout(50);
    assertThatThrownBy(() -> pair[0].getInputStream().read())
        .isInstanceOf(SocketTimeoutException.class);
    pair[1].getOutputStream().write(1);
    pair[1].close();
    // the peer's writes are dropped, as over TCP; it reads what was sent, then the end
    pair[0].getOutputStream().write(2);
    assertThat(pair[0].getInputStream().read()).isEqualTo(1);
    assertThat(pair[0].getInputStream().read()).isEqualTo(-1);
    assertThatThrownBy(pair[1]::getInputStream).isInstanceOf(SocketException.class);
  }

  @Test
  public void write_AfterTheClientClosed_ShouldFailOnTheServerEnd() throws Exception {
    InProcessSocket[] pair = InProcessSocket.pair(); // [0] the client end, [1] the server end
    pair[0].close();
    // a session streaming rows to a client that hung up ends, as over TCP
    assertThatThrownBy(() -> pair[1].getOutputStream().write(1))
        .isInstanceOf(SocketException.class)
        .hasMessage("Broken pipe");
  }

  @Test
  public void read_OnAnInterruptedThread_ShouldGoOnAndKeepTheFlag() throws Exception {
    InProcessSocket[] pair = InProcessSocket.pair();
    Thread writer =
        new Thread(
            () -> {
              try {
                Thread.sleep(100);
                pair[1].getOutputStream().write(9);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    writer.start();
    Thread.currentThread().interrupt();
    try {
      assertThat(pair[0].getInputStream().read()).isEqualTo(9);
      assertThat(Thread.interrupted()).isTrue(); // and clears it for the next test
    } finally {
      writer.join();
    }
  }

  @Test
  public void write_ShouldGrowTheBufferUpToItsMaximumBeforeWaiting() throws Exception {
    InProcessSocket[] pair = InProcessSocket.pair();
    // a batch's worth with nobody reading yet, as pgJDBC sends before it reads the replies
    pair[0].getOutputStream().write(new byte[1 << 20]);
    assertThat(pair[1].getInputStream().available()).isEqualTo(1 << 20);
    InProcessSocket.Pipe pipe = new InProcessSocket.Pipe(false);
    pipe.write(new byte[InProcessSocket.Pipe.MAX_BUFFER], 0, InProcessSocket.Pipe.MAX_BUFFER);
    assertThat(pipe.capacity()).isEqualTo(InProcessSocket.Pipe.MAX_BUFFER);
    Thread writer =
        new Thread(
            () -> {
              try {
                pipe.write(new byte[] {1}, 0, 1); // full: waits for the reader
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    writer.start();
    writer.join(200);
    assertThat(writer.isAlive()).isTrue();
    pipe.read(new byte[10], 0, 10, 0);
    writer.join(5000);
    assertThat(writer.isAlive()).isFalse();
    assertThat(pipe.available()).isEqualTo(InProcessSocket.Pipe.MAX_BUFFER - 10 + 1);
  }
}
