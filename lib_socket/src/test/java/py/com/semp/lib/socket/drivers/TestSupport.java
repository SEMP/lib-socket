package py.com.semp.lib.socket.drivers;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import py.com.semp.lib.utilidades.communication.interfaces.DataInterface;
import py.com.semp.lib.utilidades.communication.listeners.ConnectionEventListener;
import py.com.semp.lib.utilidades.communication.listeners.DataListener;

/** Servidor TCP local, listener que registra lo recibido y esperas, compartidos por los tests de los drivers. */
final class TestSupport
{
	private TestSupport()
	{
	}

	/** Servidor que devuelve (eco) todo lo que recibe. */
	static void echo(Socket socket)
	{
		try(socket)
		{
			InputStream in = socket.getInputStream();
			OutputStream out = socket.getOutputStream();
			byte[] buffer = new byte[256];
			int n;

			while((n = in.read(buffer)) != -1)
			{
				out.write(buffer, 0, n);
				out.flush();
			}
		}
		catch(IOException e)
		{
			// conexión cerrada
		}
	}

	static void waitUntil(BooleanSupplier condition, String description) throws InterruptedException
	{
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

		while(!condition.getAsBoolean())
		{
			if(System.nanoTime() > deadline)
			{
				throw new AssertionError("No se cumplió a tiempo: " + description);
			}

			Thread.sleep(10);
		}
	}

	static class RecordingListener implements DataListener, ConnectionEventListener
	{
		final List<String> chunks = new CopyOnWriteArrayList<>();
		final AtomicInteger connects = new AtomicInteger();
		final AtomicInteger disconnects = new AtomicInteger();
		volatile boolean jitter = false;

		String received()
		{
			return String.join("", this.chunks);
		}

		@Override
		public void onDataReceived(Instant instant, DataInterface dataInterface, byte[] data)
		{
			if(this.jitter)
			{
				try
				{
					Thread.sleep(ThreadLocalRandom.current().nextInt(3));
				}
				catch(InterruptedException e)
				{
					Thread.currentThread().interrupt();
				}
			}

			this.chunks.add(new String(data, StandardCharsets.US_ASCII));
		}

		@Override
		public void onDataSent(Instant instant, DataInterface dataInterface, byte[] data)
		{
		}

		@Override
		public void onSendingError(Instant instant, DataInterface dataInterface, byte[] data, Throwable throwable)
		{
		}

		@Override
		public void onReceivingError(Instant instant, DataInterface dataInterface, Throwable throwable)
		{
		}

		@Override
		public void onConnect(Instant instant, DataInterface dataInterface)
		{
			this.connects.incrementAndGet();
		}

		@Override
		public void onDisconnect(Instant instant, DataInterface dataInterface)
		{
			this.disconnects.incrementAndGet();
		}

		@Override
		public void onConnectError(Instant instant, DataInterface dataInterface, Throwable throwable)
		{
		}

		@Override
		public void onDisconnectError(Instant instant, DataInterface dataInterface, Throwable throwable)
		{
		}
	}

	/** Servidor TCP local: atiende cada conexión con el handler en un hilo propio. */
	static class TestServer implements AutoCloseable
	{
		private final ServerSocket serverSocket;
		private final AtomicInteger accepted = new AtomicInteger();

		TestServer(int port, Consumer<Socket> handler) throws IOException
		{
			this.serverSocket = new ServerSocket();
			this.serverSocket.setReuseAddress(true);
			this.serverSocket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));

			Thread acceptor = new Thread(() ->
			{
				while(!this.serverSocket.isClosed())
				{
					try
					{
						Socket socket = this.serverSocket.accept();

						this.accepted.incrementAndGet();

						Thread worker = new Thread(() -> handler.accept(socket), "test-server-conn");
						worker.setDaemon(true);
						worker.start();
					}
					catch(IOException e)
					{
						return;
					}
				}
			}, "test-server");

			acceptor.setDaemon(true);
			acceptor.start();
		}

		int getPort()
		{
			return this.serverSocket.getLocalPort();
		}

		int getAcceptedConnections()
		{
			return this.accepted.get();
		}

		@Override
		public void close() throws IOException
		{
			this.serverSocket.close();
		}
	}
}
