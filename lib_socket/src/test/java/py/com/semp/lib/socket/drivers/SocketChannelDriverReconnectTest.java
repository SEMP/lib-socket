package py.com.semp.lib.socket.drivers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import py.com.semp.lib.socket.configuration.ClientSocketConfiguration;
import py.com.semp.lib.socket.configuration.Values;
import py.com.semp.lib.socket.readers.SocketChannelDataReader;
import py.com.semp.lib.utilidades.exceptions.CommunicationException;

/**
 * Reconexión real ({@link SocketChannelDriver#requestReconnect()}) y orden de entrega de los datos
 * recibidos, contra un servidor TCP local.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class SocketChannelDriverReconnectTest
{
	private TestSupport.TestServer server;
	private SocketChannelDriver driver;
	private Thread readerThread;

	@AfterEach
	void cleanUp() throws Exception
	{
		if(this.driver != null)
		{
			try
			{
				this.driver.disconnect();
			}
			catch(CommunicationException e)
			{
				// ya desconectado
			}
		}

		if(this.readerThread != null)
		{
			this.readerThread.interrupt();
			this.readerThread.join(5_000);
		}

		if(this.server != null)
		{
			this.server.close();
		}
	}

	private ClientSocketConfiguration configuration(int port)
	{
		ClientSocketConfiguration configuration = new ClientSocketConfiguration();

		configuration.setParameter(Values.VariableNames.REMOTE_ADDRESS, "127.0.0.1");
		configuration.setParameter(Values.VariableNames.REMOTE_PORT, port);
		configuration.setParameter(Values.VariableNames.CONNECTION_TIMEOUT_MS, 2_000);

		return configuration;
	}

	/** Crea el driver con un listener que acumula lo recibido y arranca el hilo lector, como hace el adq. */
	private TestSupport.RecordingListener start(int port) throws CommunicationException
	{
		this.driver = new SocketChannelDriver();

		TestSupport.RecordingListener listener = new TestSupport.RecordingListener();

		this.driver.addDataListeners(listener);
		this.driver.addConnectionEventListeners(listener);

		SocketChannelDataReader reader = this.driver.getDataReader();

		this.readerThread = new Thread(reader, "test-reader");
		this.readerThread.setDaemon(true);
		this.readerThread.start();

		this.driver.connect(this.configuration(port));

		return listener;
	}

	@Test
	void requestReconnectAbreUnSocketNuevoYElLectorSigueLeyendo() throws Exception
	{
		this.server = new TestSupport.TestServer(0, TestSupport::echo);

		TestSupport.RecordingListener listener = this.start(this.server.getPort());

		this.driver.sendData("uno");
		TestSupport.waitUntil(() -> listener.received().equals("uno"), "eco antes de reconectar");

		SocketAddress localBefore = this.driver.getLocalAddress();

		this.driver.requestReconnect();

		assertTrue(this.driver.isConnected());
		assertFalse(this.driver.isStopping());
		assertNotEquals(localBefore, this.driver.getLocalAddress(), "debe ser un socket nuevo");
		TestSupport.waitUntil(() -> this.server.getAcceptedConnections() == 2, "el servidor acepta la segunda conexión");

		this.driver.sendData("dos");
		TestSupport.waitUntil(() -> listener.received().equals("unodos"), "eco después de reconectar");

		assertTrue(this.readerThread.isAlive(), "el hilo lector debe sobrevivir a la reconexión");

		TestSupport.waitUntil(() -> listener.connects.get() == 2 && listener.disconnects.get() == 1, "eventos onConnect/onDisconnect");
	}

	@Test
	void cierreRemotoNoTerminaElDriverYUnReintentoReconecta() throws Exception
	{
		AtomicInteger connection = new AtomicInteger();

		// La primera conexión se cierra apenas recibe algo (como un conversor que corta la sesión);
		// las siguientes hacen eco.
		this.server = new TestSupport.TestServer(0, socket ->
		{
			if(connection.incrementAndGet() == 1)
			{
				try(socket)
				{
					socket.getInputStream().read();
				}
				catch(IOException e)
				{
					// nada
				}

				return;
			}

			TestSupport.echo(socket);
		});

		TestSupport.RecordingListener listener = this.start(this.server.getPort());

		this.driver.sendData("x");

		TestSupport.waitUntil(() -> !this.driver.isConnected(), "el lector cierra el socket al detectar el cierre remoto");

		assertFalse(this.driver.isStopping(), "el driver no debe quedar terminado");
		assertTrue(this.readerThread.isAlive(), "el hilo lector sigue esperando una reconexión");

		this.driver.requestReconnect();

		this.driver.sendData("hola");
		TestSupport.waitUntil(() -> listener.received().equals("hola"), "eco por la conexión nueva");
	}

	@Test
	void reconexionFallidaNoTerminaElDriverYSePuedeReintentar() throws Exception
	{
		this.server = new TestSupport.TestServer(0, TestSupport::echo);

		int port = this.server.getPort();

		TestSupport.RecordingListener listener = this.start(port);

		this.server.close();

		assertThrows(CommunicationException.class, () -> this.driver.requestReconnect());

		assertFalse(this.driver.isConnected());
		assertFalse(this.driver.isStopping());
		assertTrue(this.readerThread.isAlive());

		this.server = new TestSupport.TestServer(port, TestSupport::echo);

		this.driver.requestReconnect();

		this.driver.sendData("ok");
		TestSupport.waitUntil(() -> listener.received().equals("ok"), "eco tras reintentar");
	}

	@Test
	void disconnectSigueSiendoFinalYTerminaElLector() throws Exception
	{
		this.server = new TestSupport.TestServer(0, TestSupport::echo);

		this.start(this.server.getPort());

		this.driver.disconnect();

		assertTrue(this.driver.isStopping());
		assertThrows(CommunicationException.class, () -> this.driver.requestReconnect());

		this.readerThread.join(5_000);
		assertFalse(this.readerThread.isAlive(), "sin drivers activos el hilo lector termina, como antes");
	}

	@Test
	void conexionInicialFallidaTerminaElLectorComoAntes() throws Exception
	{
		int freePort;

		try(ServerSocket probe = new ServerSocket(0))
		{
			freePort = probe.getLocalPort();
		}

		assertThrows(CommunicationException.class, () -> this.start(freePort));

		assertTrue(this.driver.isStopping());

		this.readerThread.join(5_000);
		assertFalse(this.readerThread.isAlive());
	}

	@Test
	void losDatosLleganEnOrdenAunqueVenganEnMuchasPorciones() throws Exception
	{
		int lines = 300;

		StringBuilder expectedBuilder = new StringBuilder();

		for(int i = 0; i < lines; i++)
		{
			expectedBuilder.append(String.format("%04d;", i));
		}

		String expected = expectedBuilder.toString();

		this.server = new TestSupport.TestServer(0, socket ->
		{
			try(socket)
			{
				socket.getInputStream().read();
				socket.setTcpNoDelay(true);

				OutputStream out = socket.getOutputStream();

				for(int i = 0; i < lines; i++)
				{
					out.write(String.format("%04d;", i).getBytes(StandardCharsets.US_ASCII));
					out.flush();

					if(i % 10 == 0)
					{
						Thread.sleep(1);
					}
				}

				Thread.sleep(2_000);
			}
			catch(IOException e)
			{
				// nada
			}
			catch(InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
		});

		this.driver = new SocketChannelDriver();

		TestSupport.RecordingListener listener = new TestSupport.RecordingListener();

		// Un listener lento y variable, como uno que loguea: con varios hilos de notificación
		// las porciones se adelantan unas a otras.
		listener.jitter = true;

		this.driver.addDataListeners(listener);

		this.readerThread = new Thread(this.driver.getDataReader(), "test-reader");
		this.readerThread.setDaemon(true);
		this.readerThread.start();

		ClientSocketConfiguration configuration = this.configuration(this.server.getPort());

		// buffer chico: cada lectura trae solo una parte de la respuesta.
		configuration.setParameter(Values.VariableNames.SOCKET_BUFFER_SIZE_BYTES, 7);

		this.driver.connect(configuration);
		this.driver.sendData("?");

		TestSupport.waitUntil(() -> listener.received().length() >= expected.length(), "recepción completa");

		assertTrue(listener.chunks.size() > 10, "la respuesta debe llegar en muchas porciones");
		assertEquals(expected, listener.received());
	}
}
