package py.com.semp.lib.socket.readers;

import java.io.IOException;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.time.Instant;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import py.com.semp.lib.socket.configuration.Values;
import py.com.semp.lib.socket.drivers.SocketChannelDriver;
import py.com.semp.lib.socket.internal.MessageUtil;
import py.com.semp.lib.socket.internal.Messages;
import py.com.semp.lib.utilidades.communication.interfaces.DataInterface;
import py.com.semp.lib.utilidades.communication.interfaces.DataReader;
import py.com.semp.lib.utilidades.communication.listeners.ConnectionEventListener;
import py.com.semp.lib.utilidades.configuration.ConfigurationValues;
import py.com.semp.lib.utilidades.exceptions.CommunicationException;
import py.com.semp.lib.utilidades.exceptions.CommunicationTimeoutException;
import py.com.semp.lib.utilidades.exceptions.ShutdownException;
import py.com.semp.lib.utilidades.log.Logger;
import py.com.semp.lib.utilidades.log.LoggerManager;
import py.com.semp.lib.utilidades.utilities.Utilities;

/**
 * Lector de datos para uno o más {@link SocketChannelDriver}, basado en un {@link Selector}.
 * <p>
 * Desde 2.2.0 el lector sigue al <b>driver</b>, no al {@link SocketChannel}: cada canal se registra
 * con el driver como attachment de su {@link SelectionKey}. Así, cuando el driver se reconecta
 * ({@link SocketChannelDriver#requestReconnect()}) y cambia de socket, el lector pasa a leer del
 * socket nuevo sin terminar su hilo. El hilo termina cuando no quedan drivers activos, es decir,
 * cuando todos fueron desconectados con {@link SocketChannelDriver#disconnect()}, fallaron su
 * conexión inicial o se llamó a {@link #stopReading()} / {@link #shutdown()}.
 * </p>
 */
public class SocketChannelDataReader implements DataReader, ConnectionEventListener
{
	private Selector selector;
	private final Set<SocketChannelDriver> drivers = ConcurrentHashMap.newKeySet();
	
	private int pollDelayMS = Values.Utilities.Defaults.POLL_DELAY_MS;
	private volatile boolean pauseReading = false;
	private volatile boolean reading = false;
	private volatile boolean readingComplete = false;
	private volatile boolean stopping = false;
	private volatile boolean shuttingDown = false;
	private volatile AtomicBoolean threadNameUpdated = new AtomicBoolean(false);
	private final ReentrantLock lock = new ReentrantLock();
	
	private static final Logger LOGGER = LoggerManager.getLogger(Values.Constants.SOCKET_CONTEXT);
	
	public SocketChannelDataReader()
	{
		super();
	}
	
	public SocketChannelDataReader(SocketChannelDriver socketChannelDriver)
	{
		this();
		
		this.addSocketChannelDriver(socketChannelDriver);
	}
	
	private void addSocketChannelDriver(SocketChannelDriver socketChannelDriver)
	{
		if(this.shuttingDown || this.stopping)
		{
			return;
		}
		
		socketChannelDriver.addConnectionEventListeners(this);
		
		this.threadNameUpdated.set(false);
		
		this.drivers.add(socketChannelDriver);
	}
	
	/**
	 * Retrieves the {@link Selector} associated with this data reader.
	 * If the selector is not already initialized, this method will initialize it in a thread-safe manner.
	 * <p>
	 * This method employs a double-checked locking pattern to ensure that the selector is initialized only once,
	 * even when accessed by multiple threads concurrently. The selector is created using {@link Selector#open()},
	 * and any {@link IOException} encountered during its creation is wrapped in a {@link CommunicationException}.
	 * </p>
	 *
	 * @return The existing or newly created {@link Selector} for this data reader.
	 * @throws CommunicationException if an error occurs while opening the selector. This exception wraps
	 * the underlying {@link IOException} and includes additional context about the error location.
	 */
	public Selector getSelector() throws CommunicationException
	{
		if(this.selector == null)
		{
			this.lock.lock();
			
			try
			{
				if(this.selector == null)
				{
					this.selector = Selector.open();
				}
			}
			catch(IOException e)
			{
				String methodName = "Selector SocketChannelDataReader::getSelector()";
				
				String errorMessage = MessageUtil.getMessage(Messages.OPENING_SELECTOR_ERROR, methodName);
				
				throw new CommunicationException(errorMessage, e);
			}
			finally
			{
				this.lock.unlock();
			}
		}
		
		return this.selector;
	}
	
	/**
	 * Main reading loop that runs asynchronously to fetch data from the receiver.
	 */
	@Override
	public void run()
	{
		this.setThreadName();
		
		while(true)
		{
			if(this.shutdownCheck())
			{
				return;
			}
			
			if(this.drivers.isEmpty())
			{
				this.stopReading();
			}
			
			if(this.stopping)
			{
				break;
			}
			
			if(!this.pauseReading)
			{
				if(this.threadNameUpdated.compareAndSet(false, true))
				{
					this.setThreadName();
				}
				
				try
				{
					this.reading = true;
					
					this.readWithTimeout();
				}
				catch(CommunicationException e)
				{
					this.stopReading();
				}
			}
			else
			{
				this.reading = false;
				this.pollDelay();
			}
		}
		
		this.completeReading();
	}
	
	private void readWithTimeout() throws CommunicationException
	{
		Selector selector = this.getSelector();
		
		int readyChannels = 0;
		
		try
		{
			readyChannels = selector.selectNow();
		}
		catch(IOException e)
		{
			String methodName = "Selector SocketChannelDataReader::readWithTimeout()";
			
			String errorMessage = MessageUtil.getMessage(Messages.SELECTING_CHANNEL_ERROR, methodName);
			
			throw new CommunicationException(errorMessage, e);
		}
		
		if(readyChannels > 0)
		{
			Set<SelectionKey> selectedKeys = selector.selectedKeys();
			
			Iterator<SelectionKey> iterator = selectedKeys.iterator();
			
			while(iterator.hasNext())
			{
				if(this.shutdownCheck())
				{
					return;
				}
				
				SelectionKey key = iterator.next();
				
				try
				{
					if(key.isValid() && key.isReadable())
					{
						this.readKey(key);
					}
				}
				catch(CommunicationException | CancelledKeyException e)
				{
					// CancelledKeyException: el driver cerró o reconectó el canal entre el select y la lectura.
					LOGGER.debug(e);
				}
				
				iterator.remove();
			}
		}
		else
		{
			this.pollDelay();
		}
	}

	private void readKey(SelectionKey key) throws CommunicationException
	{
		byte[] data = new byte[] {};
		
		Object attachment = key.attachment();
		
		if(!(attachment instanceof SocketChannelDriver))
		{
			key.cancel();
			
			return;
		}
		
		SocketChannelDriver socketChannelDriver = (SocketChannelDriver)attachment;
		
		SelectableChannel socketChannel = key.channel();
		
		Integer readTimeoutMS = this.getConfiguration(socketChannelDriver, Values.VariableNames.READ_TIMEOUT_MS, Values.Defaults.READ_TIMEOUT_MS);
		
		long readTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(readTimeoutMS);
		
		long start = System.nanoTime();
		
		do
		{
			if(this.shutdownCheck() || !socketChannelDriver.isConnected() || socketChannelDriver.getSocketChannel() != socketChannel)
			{
				return;
			}
			
			long current = System.nanoTime();
			
			if(readTimeoutNanos >= 0 && (current - start > readTimeoutNanos))
			{
				String errorMessage = MessageUtil.getMessage(Messages.READING_TIMOUT_ERROR, socketChannelDriver.getConfigurationValues().toString());
				
				CommunicationTimeoutException exception = new CommunicationTimeoutException(errorMessage);
				
				socketChannelDriver.informOnReceivingError(exception);
				
				break;
			}
			
			try
			{
				data = socketChannelDriver.readData();
			}
			catch(CommunicationException e)
			{
				// El extremo remoto cerró o la lectura falló: se cierra solo el socket. El driver sigue
				// vivo para que un reintento (requestReconnect) abra una conexión nueva; el driver se
				// termina recién con disconnect() o shutdown().
				socketChannelDriver.closeConnection();
				
				return;
			}
			
		}while(data.length == 0);
	}
	
	private boolean shutdownCheck()
	{
		if(this.shuttingDown)
		{
			return true;
		}
		
		if(Thread.currentThread().isInterrupted())
		{
			this.shutdown();
			
			return true;
		}
		
		return false;
	}
	
	private void completeReading()
	{
		try
		{
			for(SocketChannelDriver socketChannelDriver : this.drivers)
			{
				try
				{
					socketChannelDriver.disconnect();
				}
				catch(CommunicationException e)
				{
					String errorMessage = MessageUtil.getMessage(Messages.DISCONNECTION_ERROR, this.getReceiverString(socketChannelDriver));
					
					LOGGER.error(errorMessage, e);
				}
			}
			
			Selector selector = null;
			
			try
			{
				selector = this.getSelector();
				
				String methodName = "void SocketChannelDataReader::completeReading()";
				
				this.closeSelector(selector, methodName);
			}
			catch(CommunicationException e)
			{
				LOGGER.error(e);
			}
		}
		finally
		{
			this.reading = false;
			this.readingComplete = true;
		}
	}
	
	/**
	 * Retrieves a configuration value for a given name. If the value is not set, it returns the provided default value.
	 * This method uses the configuration values from the data receiver to get the setting.
	 *
	 * @param name the name of the configuration to retrieve
	 * @param defaultValue the default value to return if the configuration is not set
	 * @return the value of the configuration, or the default value if not set
	 */
	private <C> C getConfiguration(DataInterface dataReceiver, String name, C defaultValue)
	{
		ConfigurationValues configurationValues = dataReceiver.getConfigurationValues();
		
		if(configurationValues == null)
		{
			return defaultValue;
		}
		
		return configurationValues.getValue(name, defaultValue);
	}
	
	private void setThreadName()
	{
		Thread currentThread = Thread.currentThread();
		
		StringBuilder threadName = new StringBuilder();
		
		threadName.append(this.getClass().getSimpleName());
		threadName.append("_");
		threadName.append(currentThread.getId());
		threadName.append("_");
		
		int numberConnections = this.drivers.size();
		
		Iterator<SocketChannelDriver> iterator = this.drivers.iterator();
		
		if(numberConnections == 1 && iterator.hasNext())
		{
			threadName.append(iterator.next().getDynamicStringIdentifier());
		}
		else
		{
			threadName.append("connections(");
			threadName.append(numberConnections);
			threadName.append(")");
		}
		
		currentThread.setName(threadName.toString());
	}
	
	@Override
	public void startReading()
	{
		this.pauseReading = false;
	}
	
	@Override
	public void pauseReading()
	{
		this.pauseReading = true;
	}
	
	@Override
	public void stopReading()
	{
		this.stopping = true;
	}
	
	@Override
	public boolean isReading()
	{
		return this.reading;
	}
	
	@Override
	public boolean isReadingComplete()
	{
		return this.readingComplete;
	}
	
	@Override
	public boolean isShuttingDown()
	{
		return this.shuttingDown;
	}
	
	@Override
	public SocketChannelDataReader shutdown()
	{
		this.shuttingDown = true;
		
		Selector selector = null;
		
		try
		{
			selector = this.getSelector();
			
			selector.wakeup();
		}
		catch(CommunicationException e)
		{
			String methodName = "void SocketChannelDataReader::shutdown()";
			String errorMessage = MessageUtil.getMessage(Messages.SHUTDOWN_ERROR, methodName);
			
			LOGGER.error(errorMessage, e);
		}
		
		for(SocketChannelDriver socketChannelDriver : this.drivers)
		{
			this.unregisterSelector(selector, socketChannelDriver);
			
			try
			{
				socketChannelDriver.shutdown();
			}
			catch(ShutdownException e)
			{
				String methodName = "void SocketChannelDataReader::shutdown()";
				String errorMessage = MessageUtil.getMessage(Messages.SHUTDOWN_ERROR, methodName);
				
				LOGGER.error(errorMessage, e);
			}
		}
		
		String methodName = "void SocketChannelDataReader::shutdown()";
		
		try
		{
			this.closeSelector(selector, methodName);
		}
		catch(CommunicationException e)
		{
			LOGGER.error(e);
		}
		
		return this;
	}
	
	private void closeSelector(Selector selector, String methodName) throws CommunicationException
	{
		if(selector != null)
		{
			try
			{
				selector.close();
			}
			catch(IOException e)
			{
				String errorMessage = MessageUtil.getMessage(Messages.SHUTDOWN_ERROR, methodName);
				
				throw new CommunicationException(errorMessage, e);
			}
		}
	}
	
	@Override
	public void onDisconnect(Instant instant, DataInterface dataInterface)
	{
		if(this.shuttingDown)
		{
			return;
		}
		
		// Los eventos llegan en forma asíncrona: una desconexión puede ser parte de una reconexión
		// (el driver sigue activo) o la desconexión final. Solo en el segundo caso se da de baja.
		this.removeIfTerminated(dataInterface);
	}
	
	private void removeIfTerminated(DataInterface dataInterface)
	{
		if(dataInterface instanceof SocketChannelDriver)
		{
			SocketChannelDriver socketChannelDriver = (SocketChannelDriver)dataInterface;
			
			if(socketChannelDriver.isStopping() || socketChannelDriver.isShuttingDown())
			{
				this.removeDriver(socketChannelDriver);
			}
		}
	}
	
	/**
	 * Registra el canal actual del driver en el selector, con el driver como attachment.
	 * Lo llama el propio {@link SocketChannelDriver} al conectar o reconectar. Es idempotente.
	 *
	 * @param socketChannelDriver el driver cuyo canal se registra.
	 * @throws CommunicationException si el canal no se pudo registrar.
	 */
	public void registerChannel(SocketChannelDriver socketChannelDriver) throws CommunicationException
	{
		if(this.shuttingDown || this.stopping)
		{
			return;
		}
		
		this.drivers.add(socketChannelDriver);
		
		this.threadNameUpdated.set(false);
		
		this.registerSelector(socketChannelDriver);
	}
	
	/**
	 * Saca el canal actual del driver del selector, sin dar de baja al driver (por ejemplo, antes de
	 * cerrarlo para reconectar).
	 *
	 * @param socketChannelDriver el driver cuyo canal se quita.
	 */
	public void unregisterChannel(SocketChannelDriver socketChannelDriver)
	{
		Selector selector = this.selector;
		
		if(selector != null)
		{
			this.unregisterSelector(selector, socketChannelDriver);
		}
	}
	
	/**
	 * Da de baja al driver: se quita su canal del selector y el lector deja de esperarlo. Si no quedan
	 * drivers, el hilo de lectura termina.
	 *
	 * @param socketChannelDriver el driver a dar de baja.
	 */
	public void removeDriver(SocketChannelDriver socketChannelDriver)
	{
		this.unregisterChannel(socketChannelDriver);
		
		if(this.drivers.remove(socketChannelDriver))
		{
			this.threadNameUpdated.set(false);
		}
	}
	
	/**
	 * Unregisters the given {@link SocketChannelDriver}'s socket channel from the specified selector.
	 * This method is used to remove the socket channel from the selector's monitoring, typically during a shutdown or disconnection.
	 * 
	 * @param selector The {@link Selector} with which the socket channel is registered.
	 * @param socketChannelDriver The {@link SocketChannelDriver} whose socket channel is to be unregistered.
	 */
	private void unregisterSelector(Selector selector, SocketChannelDriver socketChannelDriver)
	{
		SocketChannel socketChannel = socketChannelDriver.getSocketChannel();
		
		if(selector != null && socketChannel != null)
		{
			SelectionKey selectorKey = socketChannel.keyFor(selector);
			
			if(selectorKey != null)
			{
				selectorKey.cancel();
			}
		}
	}
	
	@Override
	public void onConnect(Instant instant, DataInterface dataInterface)
	{
		if(this.shuttingDown || this.stopping)
		{
			return;
		}
		
		if(dataInterface instanceof SocketChannelDriver)
		{
			SocketChannelDriver socketChannelDriver = (SocketChannelDriver)dataInterface;
			
			// Normalmente el driver ya registró su canal en forma sincrónica; esto cubre lectores
			// que no están asociados al driver con setDataReader. Si el canal ya cambió o se cerró,
			// no hay nada que hacer.
			if(!this.drivers.contains(socketChannelDriver) || !socketChannelDriver.isConnected())
			{
				return;
			}
			
			try
			{
				this.registerSelector(socketChannelDriver);
			}
			catch(CommunicationException e)
			{
				LOGGER.error(e);
			}
		}
	}
	
	/**
	 * Registers the given {@link SocketChannelDriver}'s socket channel with the selector for read operations.
	 * This method ensures that the socket channel is ready for non-blocking read operations.
	 * 
	 * @param socketChannelDriver The {@link SocketChannelDriver} whose socket channel is to be registered.
	 * @throws CommunicationException if an I/O error occurs during the registration process.
	 */
	private void registerSelector(SocketChannelDriver socketChannelDriver) throws CommunicationException
	{
		if(this.shuttingDown || this.stopping)
		{
			return;
		}
		
		SocketChannel socketChannel = socketChannelDriver.getSocketChannel();
		
		if(socketChannel == null || !socketChannel.isOpen())
		{
			return;
		}
		
		try
		{
			if(socketChannel.isBlocking())
			{
				socketChannel.configureBlocking(false);
			}
		}
		catch(IOException e)
		{
			String errorMessage = MessageUtil.getMessage(Messages.CONFIGURE_NON_BLOCKING_ERROR, socketChannelDriver.getDynamicStringIdentifier());
			throw new CommunicationException(errorMessage, e);
		}
		
		Selector selector = this.getSelector();
		
		try
		{
			socketChannel.register(selector, SelectionKey.OP_READ, socketChannelDriver);
		}
		catch(IOException | CancelledKeyException e)
		{
			String errorMessage = MessageUtil.getMessage(Messages.OPENING_SELECTOR_ERROR, socketChannelDriver.getDynamicStringIdentifier());
			
			throw new CommunicationException(errorMessage, e);
		}
	}
	
	@Override
	public void onConnectError(Instant instant, DataInterface dataInterface, Throwable throwable)
	{
		String errorMessage;
		
		if(dataInterface == null)
		{
			errorMessage = MessageUtil.getMessage(Messages.CONNECTION_ERROR, (Object)null);
		}
		else
		{
			ConfigurationValues configurationValues = dataInterface.getConfigurationValues();
			
			errorMessage = MessageUtil.getMessage(Messages.CONNECTION_ERROR, configurationValues.toString());
		}
		
		LOGGER.debug(errorMessage, throwable);
		
		this.removeIfTerminated(dataInterface);
	}
	
	@Override
	public void onDisconnectError(Instant instant, DataInterface dataInterface, Throwable throwable)
	{
		String errorMessage;
		
		if(dataInterface == null)
		{
			errorMessage = MessageUtil.getMessage(Messages.DISCONNECTION_ERROR, (Object)null);
		}
		else
		{
			errorMessage = MessageUtil.getMessage(Messages.DISCONNECTION_ERROR, this.getReceiverString(dataInterface));
		}
		
		LOGGER.debug(errorMessage, throwable);
	}
	
	public void setPollDelayMS(int pollDelayMS)
	{
		this.pollDelayMS = pollDelayMS;
	}
	
	public int getPollDelayMS()
	{
		return this.pollDelayMS;
	}
	
	private void pollDelay()
	{
		try
		{
			Thread.sleep(this.pollDelayMS);
		}
		catch(InterruptedException e)
		{
			Thread.currentThread().interrupt();
		}
	}
	
	/**
	 * Generates a string representation of the data receiver for logging purposes. This representation includes 
	 * a timestamp and the identifier of the data receiver.
	 *
	 * @param dataInterface the data interface whose string representation is to be generated
	 * @return a string representation of the data interface
	 */
	private String getReceiverString(DataInterface dataInterface)
	{
		StringBuilder sb = new StringBuilder();
		
		sb.append(Utilities.toString(Instant.now())).append(": ");
		sb.append(dataInterface.getDynamicStringIdentifier());
		
		return sb.toString();
	}
}
