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

  @Test
  public void read_ThatEmptiesAGrownBuffer_ShouldShrinkItBack() throws Exception {
    InProcessSocket.Pipe pipe = new InProcessSocket.Pipe(false);
    pipe.write(new byte[1 << 20], 0, 1 << 20);
    assertThat(pipe.capacity()).isEqualTo(1 << 20);
    byte[] into = new byte[1 << 20];
    for (int n = 0; n < into.length; ) {
      n += pipe.read(into, n, into.length - n, 0);
    }
    assertThat(pipe.capacity()).isEqualTo(InProcessSocket.Pipe.INITIAL_BUFFER);
    pipe.write(new byte[] {5}, 0, 1);
    byte[] one = new byte[1];
    assertThat(pipe.read(one, 0, 1, 0)).isEqualTo(1);
    assertThat(one[0]).isEqualTo((byte) 5);
  }

  @Test
  public void socket_ShouldOpenNoFileDescriptor() throws Exception {
    java.lang.management.OperatingSystemMXBean os =
        java.lang.management.ManagementFactory.getOperatingSystemMXBean();
    org.junit.jupiter.api.Assumptions.assumeTrue(
        os instanceof com.sun.management.UnixOperatingSystemMXBean);
    com.sun.management.UnixOperatingSystemMXBean unix =
        (com.sun.management.UnixOperatingSystemMXBean) os;
    long before = unix.getOpenFileDescriptorCount();
    for (int i = 0; i < 200; i++) {
      InProcessSocket[] pair = InProcessSocket.pair();
      // what pgJDBC and the server ask of a socket
      for (InProcessSocket socket : pair) {
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.setSoTimeout(10);
        socket.getSendBufferSize();
        socket.getReceiveBufferSize();
        socket.setSendBufferSize(1 << 16);
        socket.setReceiveBufferSize(1 << 16);
        socket.getSoLinger();
        socket.getLocalAddress();
        socket.getLocalPort();
        socket.getRemoteSocketAddress();
        socket.getOption(java.net.StandardSocketOptions.SO_RCVBUF);
      }
      pair[0].close();
      pair[1].close();
    }
    // a little room for what the JVM opens meanwhile; a leak would be 200 or 400
    assertThat(unix.getOpenFileDescriptorCount()).isLessThan(before + 20);
  }
}
