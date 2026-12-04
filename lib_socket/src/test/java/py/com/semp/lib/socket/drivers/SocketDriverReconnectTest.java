package py.com.semp.lib.socket.drivers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import py.com.semp.lib.socket.configuration.ClientSocketConfiguration;
import py.com.semp.lib.socket.configuration.Values;
import py.com.semp.lib.utilidades.communication.interfaces.DataReader;
import py.com.semp.lib.utilidades.exceptions.CommunicationException;

/**
 * Reconexión real del driver bloqueante ({@link SocketDriver#requestReconnect()}) con el lector
 * {@code DefaultDataReader} de lib-utilidades, contra un servidor TCP local.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class SocketDriverReconnectTest
{
	private TestSupport.TestServer server;
	private SocketDriver driver;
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
		// lectura bloqueante con timeout corto: el lector no debe morir por un timeout.
		configuration.setParameter(Values.VariableNames.READ_TIMEOUT_MS, 200);
		
		return configuration;
	}
	
	/** Conecta y arranca el lector, como lo usaría una aplicación. */
	private TestSupport.RecordingListener start(int port) throws CommunicationException
	{
		this.driver = new SocketDriver();
		
		TestSupport.RecordingListener listener = new TestSupport.RecordingListener();
		
		this.driver.addDataListeners(listener);
		this.driver.addConnectionEventListeners(listener);
		
		this.driver.connect(this.configuration(port));
		
		DataReader reader = this.driver.getDataReader();
		
		this.readerThread = new Thread(reader, "test-reader");
		this.readerThread.setDaemon(true);
		this.readerThread.start();
		
		return listener;
	}
	
	@Test
	void requestReconnectAbreUnSocketNuevoYElLectorSigueLeyendo() throws Exception
	{
		this.server = new TestSupport.TestServer(0, TestSupport::echo);
		
		TestSupport.RecordingListener listener = this.start(this.server.getPort());
		
		assertTrue(this.driver.supportsReconnect());
		
		this.driver.sendData("uno".getBytes());
		TestSupport.waitUntil(() -> listener.received().equals("uno"), "eco antes de reconectar");
		
		SocketAddress localBefore = this.driver.getLocalAddress();
		
		this.driver.requestReconnect();
		
		assertTrue(this.driver.isConnected());
		assertFalse(this.driver.isStopping());
		assertNotEquals(localBefore, this.driver.getLocalAddress(), "debe ser un socket nuevo");
		
		this.driver.sendData("dos".getBytes());
		TestSupport.waitUntil(() -> listener.received().equals("unodos"), "eco después de reconectar");
		
		assertTrue(this.readerThread.isAlive(), "el hilo lector debe sobrevivir a la reconexión");
		TestSupport.waitUntil(() -> listener.connects.get() == 2 && listener.disconnects.get() == 1, "eventos onConnect/onDisconnect");
	}
	
	@Test
	void unTimeoutDeLecturaNoTerminaElLector() throws Exception
	{
		this.server = new TestSupport.TestServer(0, TestSupport::echo);
		
		TestSupport.RecordingListener listener = this.start(this.server.getPort());
		
		// varios timeouts de 200 ms sin datos
		Thread.sleep(1_000);
		
		assertTrue(this.readerThread.isAlive());
		assertTrue(this.driver.isConnected());
		
		this.driver.sendData("tarde".getBytes());
		TestSupport.waitUntil(() -> listener.received().equals("tarde"), "eco después de los timeouts");
	}
	
	@Test
	void cierreRemotoNoTerminaElDriverYUnReintentoReconecta() throws Exception
	{
		AtomicInteger connection = new AtomicInteger();
		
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
		
		this.driver.sendData("x".getBytes());
		
		TestSupport.waitUntil(() -> !this.driver.isConnected(), "el lector cierra el socket al detectar el cierre remoto");
		
		assertFalse(this.driver.isStopping(), "el driver no debe quedar terminado");
		assertTrue(this.readerThread.isAlive(), "el hilo lector sigue esperando una reconexión");
		
		this.driver.requestReconnect();
		
		this.driver.sendData("hola".getBytes());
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
		
		this.driver.sendData("ok".getBytes());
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
		assertFalse(this.readerThread.isAlive(), "disconnect termina el lector, como antes");
	}
	
	@Test
	void conexionInicialFallidaSigueTerminandoElDriver() throws Exception
	{
		int freePort;
		
		try(ServerSocket probe = new ServerSocket(0))
		{
			freePort = probe.getLocalPort();
		}
		
		assertThrows(CommunicationException.class, () -> this.start(freePort));
		
		assertTrue(this.driver.isStopping());
	}
}
