package com.scalar.db.frontend.postgres;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import javax.annotation.Nullable;

/**
 * One end of a connected pair of sockets that exchange bytes in memory, for a session served in the
 * same process (#47): no port, no file, no TLS. Reads honor {@link #setSoTimeout}, as pgJDBC needs
 * to poll for notifications; the TCP options are accepted and ignored. Closing either end ends both
 * directions: the peer reads what was already sent, then the end of the stream, and what it writes
 * is dropped.
 */
final class InProcessSocket extends Socket {
  private final Pipe in;
  private final Pipe out;
  private final InputStream input;
  private final OutputStream output;
  private volatile int soTimeout;
  private volatile boolean closed;

  @SuppressFBWarnings(
      value = "UNENCRYPTED_SOCKET",
      justification = "No network: the bytes stay in this process's memory")
  private InProcessSocket(Pipe in, Pipe out) {
    this.in = in;
    this.out = out;
    this.input =
        new InputStream() {
          @Override
          public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
          }

          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            return InProcessSocket.this.in.read(b, off, len, soTimeout);
          }

          @Override
          public int available() {
            return InProcessSocket.this.in.available();
          }

          @Override
          public void close() throws IOException {
            InProcessSocket.this.close();
          }
        };
    this.output =
        new OutputStream() {
          @Override
          public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            InProcessSocket.this.out.write(b, off, len);
          }

          @Override
          public void close() throws IOException {
            InProcessSocket.this.close();
          }
        };
  }

  /** A connected pair: what one end writes, the other reads. */
  static InProcessSocket[] pair() {
    Pipe toServer = new Pipe();
    Pipe toClient = new Pipe();
    return new InProcessSocket[] {
      new InProcessSocket(toClient, toServer), new InProcessSocket(toServer, toClient)
    };
  }

  @Override
  public InputStream getInputStream() throws IOException {
    if (closed) {
      throw new SocketException("Socket is closed");
    }
    return input;
  }

  @Override
  @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "A socket hands out its stream")
  public OutputStream getOutputStream() throws IOException {
    if (closed) {
      throw new SocketException("Socket is closed");
    }
    return output;
  }

  @Override
  public void close() {
    closed = true;
    in.close(true);
    out.close(false);
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  @Override
  public boolean isConnected() {
    return true;
  }

  @Override
  public boolean isBound() {
    return true;
  }

  @Override
  public void connect(SocketAddress endpoint, int timeout) {
    // already connected: pgJDBC connects only a socket that is not
  }

  @Override
  public synchronized void setSoTimeout(int timeout) {
    soTimeout = timeout;
  }

  @Override
  public synchronized int getSoTimeout() {
    return soTimeout;
  }

  @Override
  public void setTcpNoDelay(boolean on) {}

  @Override
  public boolean getTcpNoDelay() {
    return true;
  }

  @Override
  public void setKeepAlive(boolean on) {}

  @Override
  public boolean getKeepAlive() {
    return false;
  }

  @Override
  public void setSendBufferSize(int size) {}

  @Override
  public void setReceiveBufferSize(int size) {}

  @Override
  public void setSoLinger(boolean on, int linger) {}

  @Override
  @Nullable public InetAddress getInetAddress() {
    return null; // no network: as PostgreSQL shows a Unix-socket client
  }

  @Override
  @Nullable public SocketAddress getRemoteSocketAddress() {
    return null;
  }

  @Override
  @Nullable public SocketAddress getLocalSocketAddress() {
    return null;
  }

  @Override
  public int getPort() {
    return 0;
  }

  @Override
  public String toString() {
    return "InProcessSocket[closed=" + closed + "]";
  }

  /** Bytes one way, through a bounded buffer. */
  static final class Pipe {
    private final byte[] buffer = new byte[64 * 1024];
    private int head; // the next byte to read
    private int count;
    private boolean readerClosed; // the reading end closed its socket
    private boolean writerClosed; // the writing end closed its socket

    synchronized int read(byte[] b, int off, int len, int timeoutMillis) throws IOException {
      if (len == 0) {
        return 0;
      }
      long deadline = timeoutMillis > 0 ? System.nanoTime() + timeoutMillis * 1_000_000L : 0;
      while (count == 0) {
        if (readerClosed) {
          throw new SocketException("Socket is closed");
        }
        if (writerClosed) {
          return -1;
        }
        long waitMillis = 0;
        if (deadline != 0) {
          waitMillis = (deadline - System.nanoTime()) / 1_000_000L;
          if (waitMillis <= 0) {
            throw new SocketTimeoutException("Read timed out");
          }
        }
        await(waitMillis);
      }
      if (readerClosed) {
        throw new SocketException("Socket is closed");
      }
      int n = Math.min(len, Math.min(count, buffer.length - head));
      System.arraycopy(buffer, head, b, off, n);
      head = (head + n) % buffer.length;
      count -= n;
      notifyAll();
      return n;
    }

    synchronized void write(byte[] b, int off, int len) throws IOException {
      while (len > 0) {
        if (writerClosed) {
          throw new SocketException("Socket is closed");
        }
        if (readerClosed) {
          // dropped, as a TCP write to a closed peer is: the writer then reads what the peer sent
          // before it closed, such as a refusal, and the end of the stream
          return;
        }
        if (count == buffer.length) {
          await(0);
          continue;
        }
        int tail = (head + count) % buffer.length;
        int n = Math.min(len, Math.min(buffer.length - count, buffer.length - tail));
        System.arraycopy(b, off, buffer, tail, n);
        count += n;
        off += n;
        len -= n;
        notifyAll();
      }
    }

    synchronized int available() {
      return count;
    }

    synchronized void close(boolean reader) {
      if (reader) {
        readerClosed = true;
      } else {
        writerClosed = true;
      }
      notifyAll();
    }

    private void await(long millis) throws InterruptedIOException {
      try {
        wait(millis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("Interrupted");
      }
    }
  }
}
