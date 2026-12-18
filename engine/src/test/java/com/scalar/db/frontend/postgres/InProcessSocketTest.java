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
}
