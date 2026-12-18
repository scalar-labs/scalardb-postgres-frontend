package com.scalar.db.frontend.postgres;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.io.InputStream;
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
 * to poll for notifications; the TCP options are accepted and ignored, and so are interrupts, as by
 * a TCP socket. Closing either end ends both directions: the peer reads what was already sent, then
 * the end of the stream; what the client end then writes is dropped, and what the server end writes
 * fails, see {@link Pipe#Pipe}.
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
    Pipe toServer = new Pipe(true);
    Pipe toClient = new Pipe(false);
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
  public void close() throws IOException {
    closed = true;
    in.close(true);
    out.close(false);
    super.close(); // whatever platform socket a method not overridden here created
  }

  @Override
  public void shutdownInput() {
    in.close(true);
  }

  @Override
  public void shutdownOutput() {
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

  // Every option is answered here: the methods of Socket would create a platform socket, a file
  // descriptor that nothing else needs, to answer them (pgJDBC asks for the buffer sizes)

  @Override
  public int getSendBufferSize() {
    return Pipe.INITIAL_BUFFER;
  }

  @Override
  public int getReceiveBufferSize() {
    return Pipe.INITIAL_BUFFER;
  }

  @Override
  public int getSoLinger() {
    return -1;
  }

  @Override
  public void setReuseAddress(boolean on) {}

  @Override
  public boolean getReuseAddress() {
    return false;
  }

  @Override
  public void setTrafficClass(int tc) {}

  @Override
  public int getTrafficClass() {
    return 0;
  }

  @Override
  public void setOOBInline(boolean on) {}

  @Override
  public boolean getOOBInline() {
    return false;
  }

  @Override
  public void sendUrgentData(int data) throws IOException {
    throw new SocketException("Urgent data is not supported in-process");
  }

  @Override
  public void bind(SocketAddress bindpoint) {}

  @Override
  public void connect(SocketAddress endpoint) {}

  @Override
  public <T> Socket setOption(java.net.SocketOption<T> name, T value) {
    return this; // as the setters above: accepted and ignored
  }

  @Override
  @Nullable public <T> T getOption(java.net.SocketOption<T> name) {
    return null;
  }

  @Override
  public java.util.Set<java.net.SocketOption<?>> supportedOptions() {
    return java.util.Collections.emptySet();
  }

  @Override
  @Nullable public InetAddress getLocalAddress() {
    return null;
  }

  @Override
  public int getLocalPort() {
    return -1;
  }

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

  /** Bytes one way, through a buffer that grows up to {@link #MAX_BUFFER}. */
  static final class Pipe {
    /**
     * Bytes a direction holds before its writer waits: about what a loopback TCP connection's
     * buffers hold, as pgJDBC sends a batch before it reads the replies and relies on them.
     */
    static final int MAX_BUFFER = 4 << 20;

    private final boolean dropAfterReaderClosed;
    static final int INITIAL_BUFFER = 64 * 1024;

    // grows while full, and goes back to INITIAL_BUFFER once read empty, so an idle session that
    // once moved a large result or batch stays small
    private byte[] buffer = new byte[INITIAL_BUFFER];
    private int head; // the next byte to read
    private int count;
    private boolean readerClosed; // the reading end closed its socket
    private boolean writerClosed; // the writing end closed its socket

    /**
     * @param dropAfterReaderClosed whether a write after the reader closed is dropped, so that the
     *     writer goes on to read what the reader sent before it closed (the client end, which then
     *     reads a refusal), rather than failing as a TCP write to a closed peer soon does (the
     *     server end, whose session then ends)
     */
    Pipe(boolean dropAfterReaderClosed) {
      this.dropAfterReaderClosed = dropAfterReaderClosed;
    }

    synchronized int read(byte[] b, int off, int len, int timeoutMillis) throws IOException {
      if (len == 0) {
        return 0;
      }
      boolean interrupted = false;
      try {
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
          interrupted |= await(waitMillis);
        }
        if (readerClosed) {
          throw new SocketException("Socket is closed");
        }
        int n = Math.min(len, Math.min(count, buffer.length - head));
        System.arraycopy(buffer, head, b, off, n);
        head = (head + n) % buffer.length;
        count -= n;
        if (count == 0 && buffer.length > INITIAL_BUFFER) {
          buffer = new byte[INITIAL_BUFFER];
          head = 0;
        }
        notifyAll();
        return n;
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }

    synchronized void write(byte[] b, int off, int len) throws IOException {
      boolean interrupted = false;
      try {
        while (len > 0) {
          if (writerClosed) {
            throw new SocketException("Socket is closed");
          }
          if (readerClosed) {
            if (dropAfterReaderClosed) {
              return;
            }
            throw new SocketException("Broken pipe");
          }
          if (count == buffer.length) {
            if (buffer.length < MAX_BUFFER) {
              grow();
            } else {
              interrupted |= await(0);
              continue;
            }
          }
          int tail = (head + count) % buffer.length;
          int n = Math.min(len, Math.min(buffer.length - count, buffer.length - tail));
          System.arraycopy(b, off, buffer, tail, n);
          count += n;
          off += n;
          len -= n;
          notifyAll();
        }
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }

    private void grow() {
      byte[] larger = new byte[Math.min(MAX_BUFFER, buffer.length * 2)];
      int first = Math.min(count, buffer.length - head);
      System.arraycopy(buffer, head, larger, 0, first);
      System.arraycopy(buffer, 0, larger, first, count - first);
      buffer = larger;
      head = 0;
    }

    synchronized int capacity() {
      return buffer.length;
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

    /**
     * Waits for the other end, through interrupts as blocking socket I/O does: an interrupt must
     * not break a connection in the middle of a message. Closing either end still wakes it.
     *
     * @return whether the thread was interrupted, for the caller to set the flag again
     */
    private boolean await(long millis) {
      try {
        wait(millis);
        return false;
      } catch (InterruptedException e) {
        return true;
      }
    }
  }
}
