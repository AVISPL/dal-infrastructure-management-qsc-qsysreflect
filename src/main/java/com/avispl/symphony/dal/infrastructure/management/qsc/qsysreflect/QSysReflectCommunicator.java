/*
 * Copyright (c) 2022 AVI-SPL, Inc. All Rights Reserved.
 */
package com.avispl.symphony.dal.infrastructure.management.qsc.qsysreflect;

import java.io.IOException;

import javax.security.auth.login.FailedLoginException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.avispl.symphony.api.dal.dto.monitor.ExtendedStatistics;
import com.avispl.symphony.api.dal.dto.monitor.Statistics;
import com.avispl.symphony.api.dal.dto.monitor.aggregator.AggregatedDevice;
import com.avispl.symphony.api.dal.error.ResourceNotReachableException;
import com.avispl.symphony.api.dal.monitor.Monitorable;
import com.avispl.symphony.api.dal.monitor.aggregator.Aggregator;
import com.avispl.symphony.dal.aggregator.parser.AggregatedDeviceProcessor;
import com.avispl.symphony.dal.aggregator.parser.PropertiesMapping;
import com.avispl.symphony.dal.aggregator.parser.PropertiesMappingParser;
import com.avispl.symphony.dal.communicator.RestCommunicator;
import com.avispl.symphony.dal.infrastructure.management.qsc.qsysreflect.dto.SystemResponse;
import com.avispl.symphony.dal.infrastructure.management.qsc.qsysreflect.utils.QSysReflectConstant;
import com.avispl.symphony.dal.infrastructure.management.qsc.qsysreflect.utils.QSysReflectSystemMetric;
import com.avispl.symphony.dal.util.StringUtils;

/**
 * Q-Sys Reflect Enterprise Management Communicator
 * Supported features are:
 * Monitoring Aggregated Device:
 * <ul>
 * <li> - Online / Offline Status</li>
 * <li> - Firmware Version</li>
 * <li> - Device ID</li>
 * <li> - Device Model</li>
 * <li> - Device Name</li>
 * <li> - Serial Number</li>
 * </ul>
 *
 * @author Duy Nguyen, Ivan, Harry
 * @version 2.0.0
 * @since 2.0.0
 */
public class QSysReflectCommunicator extends RestCommunicator implements Aggregator, Monitorable {
	/**
	 * Process that is running constantly and triggers collecting data from Q-Sys API endpoints, based on the given timeouts and thresholds.
	 *
	 * @author Maksym.Rossiytsev, Ivan
	 * @since 1.0.0
	 */
	class QSysDeviceDataLoader implements Runnable {
		private volatile boolean inProgress;

		public QSysDeviceDataLoader() {
			inProgress = true;
		}

		@Override
		public void run() {
			try {
				mainloop:
				while (inProgress) {
					try {
						TimeUnit.MILLISECONDS.sleep(500);
					} catch (InterruptedException e) {
						// Ignore for now
					}

					if (!inProgress) {
						break mainloop;
					}

					// next line will determine whether QSys monitoring was paused
					updateAggregatorStatus();
					if (devicePaused) {
						System.out.println("Device is paused. Waiting for new monitoring cycle to continue.");
						// the next cycle is measured from its own start, not across the pause
						lastPassCompletedTimestamp = 0;
						continue mainloop;
					}
					if (logger.isDebugEnabled()) {
						logger.debug("Fetching Q-Sys core devices and system information list");
					}
					long currentTimestamp = System.currentTimeMillis();
					if (validDeviceMetaDataRetrievalPeriodTimestamp <= currentTimestamp) {
						validDeviceMetaDataRetrievalPeriodTimestamp = currentTimestamp + deviceMetaDataRetrievalTimeout;
						if (!runCollectionPass()) {
							break mainloop; // destroyed
						}
						// one cycle of this loop: from the previous data update to this one (the collection pass plus the waits
						// before it), i.e. how often each device's data is refreshed. The first cycle is the pass itself.
						long passCompleted = System.currentTimeMillis();
						long cycleStart = lastPassCompletedTimestamp > 0 ? lastPassCompletedTimestamp : currentTimestamp;
						lastMonitoringCycleDuration = Math.max(Math.round((passCompleted - cycleStart) / 1000.0), 1L);
						lastPassCompletedTimestamp = passCompleted;
					} else if (logger.isDebugEnabled()) {
						logger.debug(String.format("Aggregated devices data and system information retrieval is in cool down. %s seconds left",
								(validDeviceMetaDataRetrievalPeriodTimestamp - currentTimestamp) / 1000));
					}
					if (!inProgress) {
						break mainloop;
					}

					if (publishedDevices.isEmpty()) {
						continue mainloop;
					}

					nextDevicesCollectionIterationTimestamp = System.currentTimeMillis();
					while (nextDevicesCollectionIterationTimestamp > System.currentTimeMillis()) {
						try {
							TimeUnit.MILLISECONDS.sleep(1000);
						} catch (InterruptedException e) {
							System.out.println("Core loop interrupted");
						}
					}

					// We don't want to fetch devices statuses too often, so by default it's currentTime + monitoringRate in ms
					// otherwise - the variable is reset by the retrieveMultipleStatistics() call, which
					// launches devices detailed statistics collection
					try {
						nextDevicesCollectionIterationTimestamp = System.currentTimeMillis() + (getMonitoringRate() * 60000L);
					} catch (NoSuchMethodError nsme) {
						nextDevicesCollectionIterationTimestamp = System.currentTimeMillis() + 60000L;
						logger.warn("Unsupported feature: getMonitoringRate isn't available on current Cloud Connector version.", nsme);
					}

					if (logger.isDebugEnabled()) {
						logger.debug("Finished collecting devices statistics cycle at " + new Date());
					}
				}
			} catch (Throwable e) {
				// the loader ends here; keepCollectionAlive() starts a new one on the next monitoring cycle
				logger.error("Q-SYS Reflect data loader stopped unexpectedly", e);
			}
			// Finished collecting
		}

		/**
		 * Triggers main loop to stop
		 */
		public void stop() {
			inProgress = false;
		}
	}

	/**
	 * Executor that runs all the async operations, that {@link #deviceDataLoader} is posting and
	 * {@link #devicesExecutionPool} is keeping track of
	 */
	private volatile ExecutorService executorService;

	/**
	 * The running {@link #deviceDataLoader} task, to restart the loader when it has ended
	 */
	private volatile Future<?> deviceDataLoaderTask;

	/**
	 * Pool for keeping all the async operations in, to track any operations in progress and cancel them if needed
	 */
	private List<Future> devicesExecutionPool = new ArrayList<>();

	/**
	 * Update the status of the device.
	 * The device is considered as paused if did not receive any retrieveMultipleStatistics()
	 * calls during {@link QSysReflectCommunicator#validRetrieveStatisticsTimestamp}
	 */
	private synchronized void updateAggregatorStatus() {
		devicePaused = validRetrieveStatisticsTimestamp < System.currentTimeMillis();
	}

	/**
	 * Uptime time stamp to valid one
	 */
	private synchronized void updateValidRetrieveStatisticsTimestamp() {
		validRetrieveStatisticsTimestamp = System.currentTimeMillis() + retrieveStatisticsTimeOut;
		updateAggregatorStatus();
	}

	/**
	 * This parameter holds timestamp of when we need to stop performing API calls
	 * It used when device stop retrieving statistic. Updated each time of called #retrieveMultipleStatistics
	 */
	private volatile long validRetrieveStatisticsTimestamp;

	/**
	 * Indicates whether a device is considered as paused.
	 * True by default so if the system is rebooted and the actual value is lost -> the device won't start stats
	 * collection unless the {@link QSysReflectCommunicator#retrieveMultipleStatistics()} method is called which will change it
	 * to a correct value
	 */
	private volatile boolean devicePaused = true;

	/**
	 * Aggregator inactivity timeout. If the {@link QSysReflectCommunicator#retrieveMultipleStatistics()}  method is not
	 * called during this period of time - device is considered to be paused, thus the Cloud API
	 * is not supposed to be called
	 */
	private long retrieveStatisticsTimeOut = 3 * 60 * 1000;

	/**
	 * Device metadata retrieval timeout. The general devices list is retrieved once during this time period.
	 */
	private long deviceMetaDataRetrievalTimeout = 60 * 1000 / 2;

	/**
	 * If the {@link QSysReflectCommunicator#deviceMetaDataRetrievalTimeout} is set to a value that is too small -
	 * devices list will be fetched too frequently. In order to avoid this - the minimal value is based on this value.
	 */
	private static final long defaultMetaDataTimeout = 60 * 1000 / 2;


	/**
	 * Time period within which the device metadata (basic devices information) cannot be refreshed.
	 * Ignored if device list is not yet retrieved or the cached device list is empty {@link QSysReflectCommunicator#aggregatedDevicesMap}
	 */
	private volatile long validDeviceMetaDataRetrievalPeriodTimestamp;

	/**
	 * We don't want the statistics to be collected constantly, because if there's not a big list of devices -
	 * new devices' statistics loop will be launched before the next monitoring iteration. To avoid that -
	 * this variable stores a timestamp which validates it, so when the devices' statistics is done collecting, variable
	 * is set to currentTime + 30s, at the same time, calling {@link #retrieveMultipleStatistics()} and updating the
	 * {@link #aggregatedDevicesMap} resets it to the currentTime timestamp, which will re-activate data collection.
	 */
	private long nextDevicesCollectionIterationTimestamp;

	private AggregatedDeviceProcessor aggregatedDeviceProcessorCores;
	private AggregatedDeviceProcessor aggregatedDeviceProcessorDevices;

	/**
	 * Runner service responsible for collecting data
	 */
	private QSysDeviceDataLoader deviceDataLoader;

	/**
	 * Q-Sys Reflect API Token
	 */
	private String apiToken;

	/**
	 * List of aggregated device
	 */
	private Map<String, AggregatedDevice> aggregatedDevicesMap = new ConcurrentHashMap<>();

	/**
	 * The devices of the last complete collection pass, after the filters: what Symphony gets from
	 * retrieveMultipleStatistics() and what MonitoredDevicesTotal counts. Replaced as a whole at the end of each pass,
	 * while {@link #aggregatedDevicesMap} is the loader's working copy
	 */
	private volatile Map<String, AggregatedDevice> publishedDevices = Collections.emptyMap();

	/**
	 * List of Systems retrieved during last cycle
	 * */
	private Map<String, Set<String>> lastSystemsRetrieved = new HashMap<>();

	/**
	 * List of Cores retrieved during last cycle
	 * */
	private Set<String> lastCoresRetrieved = new HashSet<String>();
	/**
	 * List of System Response
	 */
	private final List<SystemResponse> systemResponse = Collections.synchronizedList(new ArrayList<>());

	/**
	 * List of System Response filter
	 */
	private final List<SystemResponse> systemResponseFilterList = Collections.synchronizedList(new ArrayList<>());

	/**
	 * Error of the last system information retrieval; null after a successful one. Kept until the next successful
	 * retrieval, so a persistent failure is reported on every monitoring cycle instead of being raised and cleared.
	 */
	private volatile String systemRetrievalError;

	/**
	 * True when the last /systems request was rejected because of the API token
	 */
	private volatile boolean systemRetrievalLoginFailed;
	private final ObjectMapper objectMapper = new ObjectMapper();

	/**
	 * Adapter metadata properties - adapter version and build date
	 */
	private Properties adapterProperties;

	/**
	 * Device adapter instantiation timestamp.
	 */
	private long adapterInitializationTimestamp;

	/**
	 * The duration of the last monitoring cycle, in seconds: the time between the two latest data updates of the
	 * loader (collection pass plus the waits before it), so how often each device's data is refreshed
	 * */
	private Long lastMonitoringCycleDuration;

	/**
	 * When the loader last finished a collection pass and published the devices; 0 before the first pass and after a pause
	 */
	private volatile long lastPassCompletedTimestamp;

	/**
	 * Map of device id and status message
	 */
	private Map<String, String> deviceStatusMessageMap = new HashMap<>();

	/**
	 * Adapter Properties - (Optional) filter option: string of model names (separated by commas)
	 */
	private String filterModel;

	/**
	 * Adapter Properties - (Optional) filter option: string of status messages (separated by commas)
	 */
	private String filterDeviceStatusMessage;

	/**
	 * Adapter Properties - (Optional) filter option: string of system name (separated by commas)
	 */
	private String filterSystemName;

	/**
	 * Adapter Properties - (Optional) filter option: string of type (separated by commas)
	 */
	private String filterType;

	/**
	 * Retrieves {@code {@link #filterSystemName}}
	 *
	 * @return value of {@link #filterSystemName}
	 */
	public String getFilterSystemName() {
		return filterSystemName;
	}

	/**
	 * Sets {@code filterSystemName}
	 *
	 * @param filterSystemName the {@code java.lang.String} field
	 */
	public void setFilterSystemName(String filterSystemName) {
		this.filterSystemName = filterSystemName;
	}

	/**
	 * Retrieves {@code {@link #filterType}}
	 *
	 * @return value of {@link #filterType}
	 */
	public String getFilterType() {
		return filterType;
	}

	/**
	 * Sets {@code filterType}
	 *
	 * @param filterType the {@code java.lang.String} field
	 */
	public void setFilterType(String filterType) {
		this.filterType = filterType;
	}

	/**
	 * Retrieves {@code {@link #filterModel }}
	 *
	 * @return value of {@link #filterModel}
	 */
	public String getFilterModel() {
		return filterModel;
	}

	/**
	 * Sets {@code filterDeviceModel}
	 *
	 * @param filterModel the {@code java.lang.String} field
	 */
	public void setFilterModel(String filterModel) {
		this.filterModel = filterModel;
	}

	/**
	 * Retrieves {@code {@link #filterDeviceStatusMessage }}
	 *
	 * @return value of {@link #filterDeviceStatusMessage}
	 */
	public String getFilterDeviceStatusMessage() {
		return filterDeviceStatusMessage;
	}

	/**
	 * Sets {@code filterStatusMessage}
	 *
	 * @param filterDeviceStatusMessage the {@code java.lang.String} field
	 */
	public void setFilterDeviceStatusMessage(String filterDeviceStatusMessage) {
		this.filterDeviceStatusMessage = filterDeviceStatusMessage;
	}

	/**
	 * Retrieves {@code {@link #deviceMetaDataRetrievalTimeout }}
	 *
	 * @return value of {@link #deviceMetaDataRetrievalTimeout}
	 */
	public long getDeviceMetaDataRetrievalTimeout() {
		return deviceMetaDataRetrievalTimeout;
	}

	/**
	 * Sets {@code deviceMetaDataInformationRetrievalTimeout}
	 *
	 * @param deviceMetaDataRetrievalTimeout the {@code long} field
	 */
	public void setDeviceMetaDataRetrievalTimeout(long deviceMetaDataRetrievalTimeout) {
		this.deviceMetaDataRetrievalTimeout = Math.max(defaultMetaDataTimeout, deviceMetaDataRetrievalTimeout);
	}

	/**
	 * Build instance of QSysReflectCommunicator
	 * Setup aggregated devices processor
	 *
	 * @throws IOException if unable to locate mapping ymp file or properties file
	 */
	public QSysReflectCommunicator() throws IOException {
		Map<String, PropertiesMapping> mapping = new PropertiesMappingParser().loadYML(QSysReflectConstant.MODEL_MAPPING_QSYS_CORE, getClass());
		aggregatedDeviceProcessorCores = new AggregatedDeviceProcessor(mapping);

		Map<String, PropertiesMapping> mappingGeneric = new PropertiesMappingParser().loadYML(QSysReflectConstant.MODEL_MAPPING_GENERIC, getClass());
		aggregatedDeviceProcessorDevices = new AggregatedDeviceProcessor(mappingGeneric);

		adapterProperties = new Properties();
		adapterProperties.load(getClass().getResourceAsStream("/application.properties"));
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	protected void internalInit() throws Exception {
		this.setTrustAllCertificates(true);
		if (logger.isDebugEnabled()) {
			logger.debug("Internal init is called.");
		}
		apiToken = this.getPassword();
		this.setBaseUri(QSysReflectConstant.QSYS_BASE_URL);
		if (checkValidApiToken()) {
			startCollection();
			validDeviceMetaDataRetrievalPeriodTimestamp = System.currentTimeMillis();
		}
		adapterInitializationTimestamp = System.currentTimeMillis();
		super.internalInit();
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	protected void internalDestroy() {
		if (logger.isDebugEnabled()) {
			logger.debug("Internal destroy is called.");
		}

		if (deviceDataLoader != null) {
			deviceDataLoader.stop();
			deviceDataLoader = null;
		}

		if (executorService != null) {
			executorService.shutdownNow();
			executorService = null;
		}
		deviceDataLoaderTask = null;

		devicesExecutionPool.forEach(future -> future.cancel(true));
		devicesExecutionPool.clear();

		aggregatedDevicesMap.clear();
		publishedDevices = Collections.emptyMap();
		lastPassCompletedTimestamp = 0;
		lastMonitoringCycleDuration = null;
		systemResponse.clear();
		systemRetrievalError = null;
		systemRetrievalLoginFailed = false;
		super.internalDestroy();
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	protected void authenticate() {
		// Q-Sys Reflect only require API token for each request.
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	protected HttpHeaders putExtraRequestHeaders(HttpMethod httpMethod, String uri, HttpHeaders headers) {
		headers.setBearerAuth(apiToken);
		return headers;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public List<Statistics> getMultipleStatistics() throws Exception {
		try {
			retrieveStatisticsTimeOut = getMonitoringRate() * 180000L;
		} catch (NoSuchMethodError nsme) {
			logger.warn("Unsupported feature: getMonitoringRate isn't available on current Cloud Connector version.", nsme);
		}
		if (!checkValidApiToken()) {
			throw new FailedLoginException("API Token cannot be null or empty, please enter valid API token in the password field.");
		}
		// When this method throws, Symphony skips retrieveMultipleStatistics() for the cycle. Keep the collector
		// running from here too, otherwise it pauses and the error that only it can clear stays raised for good.
		keepCollectionAlive();
		Map<String, String> statistics = new HashMap<>();
		Map<String, String> dynamicStatistics = new HashMap<>();
		ExtendedStatistics extendedStatistics = new ExtendedStatistics();
		populateSystemData(statistics);
		populateAdapterMetadata(statistics, dynamicStatistics);
		extendedStatistics.setStatistics(statistics);
		extendedStatistics.setDynamicStatistics(dynamicStatistics);
		String systemError = systemRetrievalError;
		if (systemError != null) {
			if (systemRetrievalLoginFailed) {
				throw new FailedLoginException(systemError);
			}
			throw new ResourceNotReachableException(systemError);
		}
		return Collections.singletonList(extendedStatistics);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public List<AggregatedDevice> retrieveMultipleStatistics() {
		if (checkValidApiToken()) {
			keepCollectionAlive();
			nextDevicesCollectionIterationTimestamp = System.currentTimeMillis();
		}
		if (publishedDevices.isEmpty()) {
			return Collections.emptyList();
		}
		List<AggregatedDevice> resultAggregatedDeviceList = cloneAggregatedDeviceList();
		populateDeviceUptime(resultAggregatedDeviceList);
		return resultAggregatedDeviceList;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public List<AggregatedDevice> retrieveMultipleStatistics(List<String> listDeviceId) {
		return retrieveMultipleStatistics().stream().filter(aggregatedDevice -> listDeviceId.contains(aggregatedDevice.getDeviceId())).collect(Collectors.toList());
	}

	/**
	 * Marks the aggregator as monitored (so the collector doesn't pause) and makes sure the collector is running.
	 * Called from both getMultipleStatistics() and retrieveMultipleStatistics().
	 */
	private synchronized void keepCollectionAlive() {
		// After changing properties on the fly the adapter can be destroyed without being initialized again, and the
		// loader ends for good if it throws: in both cases start collection again, keeping the devices already collected
		if (executorService == null || executorService.isShutdown() || deviceDataLoaderTask == null || deviceDataLoaderTask.isDone()) {
			startCollection();
		}
		updateValidRetrieveStatisticsTimestamp();
	}

	/**
	 * Starts this instance's executor (when it has none) and a new data loader on it, stopping the previous loader
	 */
	private synchronized void startCollection() {
		if (deviceDataLoader != null) {
			deviceDataLoader.stop();
		}
		if (executorService == null || executorService.isShutdown()) {
			executorService = Executors.newFixedThreadPool(8);
		}
		deviceDataLoader = new QSysDeviceDataLoader();
		deviceDataLoaderTask = executorService.submit(deviceDataLoader);
	}

	/**
	 * Clone an aggregated device list that based on aggregatedDeviceList variable
	 *
	 * @return List<AggregatedDevice>
	 */
	private List<AggregatedDevice> cloneAggregatedDeviceList() {
		try {
			List<AggregatedDevice> resultAggregatedDeviceList = new ArrayList<>();
			for (AggregatedDevice aggregatedDevice : publishedDevices.values()) {
				if (aggregatedDevice == null) {
					this.logger.warn("Found null AggregatedDevice in aggregatedDeviceList, skipping");
					continue;
				}
				AggregatedDevice newClonedAggregatedDevice = new AggregatedDevice();
				newClonedAggregatedDevice.setDeviceId(aggregatedDevice.getDeviceId());
				newClonedAggregatedDevice.setDeviceModel(aggregatedDevice.getDeviceModel());
				newClonedAggregatedDevice.setDeviceName(aggregatedDevice.getDeviceName());
				newClonedAggregatedDevice.setSerialNumber(aggregatedDevice.getSerialNumber());
				newClonedAggregatedDevice.setDeviceType(aggregatedDevice.getDeviceType());
				newClonedAggregatedDevice.setDeviceMake(aggregatedDevice.getDeviceMake());
                Map<String, String> newProperties = new HashMap<>(aggregatedDevice.getProperties());
				// a field Q-SYS Reflect doesn't report maps to null: leave the property out
				newProperties.values().removeIf(Objects::isNull);
				boolean deviceOnline =
						QSysReflectConstant.RUNNING.equals(deviceStatusMessageMap.get(aggregatedDevice.getDeviceId())) || QSysReflectConstant.OK.equals(deviceStatusMessageMap.get(aggregatedDevice.getDeviceId()));
				newClonedAggregatedDevice.setDeviceOnline(deviceOnline);
				newClonedAggregatedDevice.setProperties(newProperties);
				resultAggregatedDeviceList.add(newClonedAggregatedDevice);
			}
			return resultAggregatedDeviceList;
		} catch (Exception e) {
			this.logger.error("Failed to cloneAggregatedDeviceList", e);
			return new ArrayList<>();
		}
	}

	/**
	 * Populate filter list of aggregated devices based
	 *
	 * @param filterName the filterName is name of filter
	 * @param valueOf value of a device the filter compares to
	 */
	private void populateFilter(String filterName, Function<AggregatedDevice, String> valueOf) {
		try {
			if (!StringUtils.isNullOrEmpty(filterName) && !QSysReflectConstant.DOUBLE_QUOTES.equals(filterName)) {
				List<String> filterTypeValues = handleListExtractFilter(filterName);
				if (logger.isDebugEnabled()) {
					logger.debug(String.format("Applying device filter with values(s): %s", filterName));
				}
				List<AggregatedDevice> filteredAggregatedDevice = new ArrayList<>();
					for (AggregatedDevice aggregatedDevice : aggregatedDevicesMap.values()) {
						for (String type : filterTypeValues) {
							if (type.equals(valueOf.apply(aggregatedDevice))) {
								filteredAggregatedDevice.add(aggregatedDevice);
							}
						}
					}
				Set<String> keepIds = filteredAggregatedDevice.stream()
						.map(AggregatedDevice::getDeviceId)
						.collect(Collectors.toSet());
				aggregatedDevicesMap.keySet().retainAll(keepIds);
			}
		} catch (Exception e) {
			this.logger.error("Failed to populateFilter", e);
		}
	}

	/**
	 * Filter list of aggregated devices based on device model
	 */
	private void filterDeviceModel() {
		try {
			if (!StringUtils.isNullOrEmpty(filterModel) && !QSysReflectConstant.DOUBLE_QUOTES.equals(filterModel)) {
				List<String> filterDeviceModelValues = handleListExtractFilter(filterModel);
				if (logger.isDebugEnabled()) {
					logger.debug(String.format("Applying device model filter with values(s): %s", filterModel));
				}
				List<AggregatedDevice> filteredAggregatedDevice = new ArrayList<>();
				for (AggregatedDevice aggregatedDevice : aggregatedDevicesMap.values()) {
					for (String modelName : filterDeviceModelValues) {
						if (modelName.equals(aggregatedDevice.getDeviceModel())) {
							filteredAggregatedDevice.add(aggregatedDevice);
						}
					}
				}
				Set<String> keepIds = filteredAggregatedDevice.stream()
						.map(AggregatedDevice::getDeviceId)
						.collect(Collectors.toSet());
				aggregatedDevicesMap.keySet().retainAll(keepIds);
			}
		} catch (Exception e) {
			this.logger.error("Unable to apply device model (filterModel property) filtering.", e);
		}
	}

	/**
	 * Populate status message from the API
	 */
	private void populateDeviceStatusMessage() {
		try {
			aggregatedDevicesMap.forEach((deviceId, device) -> aggregatedDevicesMap.compute(deviceId, (k, dev) -> {
				if (dev == null) dev = new AggregatedDevice();
				Map<String,String> props = new HashMap<>(dev.getProperties());
				props.put(QSysReflectConstant.DEVICE_STATUS_MESSAGE, deviceStatusMessageMap.get(k));
				dev.setProperties(props);
				return dev;
			}));
		} catch (Exception e) {
			logger.error("Unable to retrieve device status message.", e);
		}
	}

	/**
	 * Populate device uptime from the API
	 *
	 * @param resultAggregatedDeviceList list of aggregated device that need to update device uptime
	 */
	private void populateDeviceUptime(List<AggregatedDevice> resultAggregatedDeviceList) {
		for (int i = 0; i < resultAggregatedDeviceList.size(); i++) {
			AggregatedDevice aggregatedDevice = resultAggregatedDeviceList.get(i);
			Map<String, String> properties = aggregatedDevice.getProperties();
			String startAt = properties.get(QSysReflectConstant.START_AT);
			String uptime = properties.get(QSysReflectConstant.DEVICE_UPTIME);

			Long uptimeValue = parseTimestamp(uptime);
			Long startAtValue = parseTimestamp(startAt);
			if (uptimeValue != null) {
				properties.put(QSysReflectConstant.DEVICE_UPTIME, handleNormalizeUptime(uptimeValue));
				putUptimeMinutes(properties, QSysReflectConstant.DEVICE_UPTIME_MIN, uptimeValue);
			} else if (startAtValue != null) {
				properties.put(QSysReflectConstant.START_AT, handleNormalizeUptime(startAtValue));
			} else {
				properties.put(QSysReflectConstant.START_AT, QSysReflectConstant.NONE);
			}
			resultAggregatedDeviceList.set(i, aggregatedDevice);
		}
	}

	/**
	 * One collection pass in the loader thread: systems, cores, the items of every system (on the executor, waiting for
	 * all of them), stale devices removed and the filters applied. Only then the result is published to
	 * {@link #publishedDevices}, so Symphony never sees a half-collected or not yet filtered device list.
	 *
	 * @return false if the adapter was destroyed during the pass
	 */
	private boolean runCollectionPass() {
		retrieveSystemInfo();
		retrieveDevices();
		filterBySystemName();
		if (!systemResponse.isEmpty()) {
			List<SystemResponse> systemResponseFilter = StringUtils.isNullOrEmpty(filterSystemName) ? new ArrayList<>(systemResponse) : new ArrayList<>(systemResponseFilterList);
			ExecutorService pool = executorService;
			if (pool == null || pool.isShutdown()) {
				return false;
			}
			Set<String> processedSystemIds = new HashSet<>();
			List<Future<?>> futures = new ArrayList<>();
			for (SystemResponse system : systemResponseFilter) {
				processedSystemIds.add(String.valueOf(system.getId()));
				futures.add(pool.submit(() -> {
					try {
						populateDeviceDetails(system);
					} catch (Exception e) {
						logger.error(String.format("Exception during retrieve '%s' data processing.", system.getName()), e);
					}
				}));
			}
			devicesExecutionPool.addAll(futures);
			try {
				for (Future<?> future : futures) {
					try {
						future.get();
					} catch (ExecutionException | CancellationException e) {
						// logged by the task; the system keeps the devices it had
					}
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			} finally {
				devicesExecutionPool.removeAll(futures);
			}

			// Remove devices belonging to systems that no longer exist
			Set<String> staleSystemIds = new HashSet<>(lastSystemsRetrieved.keySet());
			staleSystemIds.removeAll(processedSystemIds);
			for (String staleId : staleSystemIds) {
				Set<String> staleDevices = lastSystemsRetrieved.remove(staleId);
				if (staleDevices != null) {
					aggregatedDevicesMap.keySet().removeAll(staleDevices);
					staleDevices.forEach(deviceStatusMessageMap::remove);
				}
			}
		}

		if (StringUtils.isNullOrEmpty(filterSystemName) || !systemResponseFilterList.isEmpty()) {
			applyAggregatedDeviceFiltering();
		} else {
			aggregatedDevicesMap.clear();
		}
		publishedDevices = Collections.unmodifiableMap(new LinkedHashMap<>(aggregatedDevicesMap));
		if (logger.isDebugEnabled()) {
			logger.debug(String.format("Published aggregated devices: %s", publishedDevices));
		}
		return true;
	}

	/**
	 * Get list of device every 30 seconds
	 * API Endpoint: /cores
	 * Success: Return a list of devices(cores) within the organization
	 */
	private void retrieveDevices() {
		try {
			JsonNode devices = this.fetchData(QSysReflectConstant.QSYS_URL_CORES, JsonNode.class);

			List<AggregatedDevice> extractedDevices = aggregatedDeviceProcessorCores.extractDevices(devices);
			Set<String> localCores = new HashSet<>();

			// Populate deviceStatusMessageMap once per device, outside any filter logic
			for (AggregatedDevice device : extractedDevices) {
				if (device == null) {
					this.logger.warn("Found null AggregatedDevice in aggregatedDeviceList, skipping");
					continue;
				}
				Map<String, String> deviceProperties = device.getProperties();
				deviceStatusMessageMap.put(device.getDeviceId(), deviceProperties.get(QSysReflectConstant.DEVICE_STATUS_MESSAGE));
			}

			if (StringUtils.isNotNullOrEmpty(filterSystemName)) {
				List<String> filterSystemNameValues = handleListExtractFilter(filterSystemName);
				synchronized (systemResponse) {
					for (SystemResponse system : systemResponse) {
						if (!filterSystemNameValues.contains(system.getName())) {
							continue;
						}
						for (AggregatedDevice aggregatedDevice : extractedDevices) {
							if (aggregatedDevice == null) {
								continue;
							}
							if (aggregatedDevice.getDeviceName().equals(system.getCoreName())) {
								String deviceId = aggregatedDevice.getDeviceId();
								localCores.add(deviceId);
								aggregatedDevicesMap.put(deviceId, aggregatedDevice);
							}
						}
					}
				}
			} else {
				for (AggregatedDevice device : extractedDevices) {
					if (device == null) {
						continue;
					}
					String deviceId = device.getDeviceId();
					localCores.add(deviceId);
					aggregatedDevicesMap.put(deviceId, device);
				}
			}

			Map<String, SystemResponse> byCoreId =
					systemResponse.stream().collect(Collectors.toMap(r -> String.valueOf(r.getCoreId()), Function.identity(), (a, b) -> a));

			// Clean up removed cores
			if (!lastCoresRetrieved.isEmpty()) {
				Set<String> missingCores = new HashSet<>(lastCoresRetrieved);
				missingCores.removeAll(localCores);
				aggregatedDevicesMap.keySet().removeAll(missingCores);
				missingCores.forEach(deviceStatusMessageMap::remove);
			}
			lastCoresRetrieved.clear();
			lastCoresRetrieved.addAll(localCores);

			// Only update core devices, not all entries in the map
			for (String deviceId : localCores) {
				AggregatedDevice device = aggregatedDevicesMap.get(deviceId);
				if (device == null) {
					continue;
				}
				device.setDeviceType(QSysReflectConstant.CORE);
				SystemResponse core = byCoreId.get(deviceId);
				if (core != null) {
					device.setDeviceName(buildDeviceName(core.getName(), device.getProperties().get(QSysReflectConstant.SITE_NAME), device.getDeviceName()));
				}
			}
		} catch (Exception e) {
			logger.error(String.format("Aggregated Device Data Retrieval-Error: %s", e.getMessage()), e);
		}
	}
	/**
	 * Get list of device every 30 seconds
	 *
	 * API Endpoint: /systems/{id}/items
	 * Success: Return a list of devices within the organization
	 */
	private void populateDeviceDetails(SystemResponse deviceSystem) {
		try {
			String deviceId = String.valueOf(deviceSystem.getId());
			JsonNode responseDeviceList = this.fetchData(QSysReflectConstant.QSYS_URL_SYSTEMS + "/" + deviceId + QSysReflectConstant.QSYS_URL_ITEMS, JsonNode.class);

			List<AggregatedDevice> devices = aggregatedDeviceProcessorDevices.extractDevices(responseDeviceList);
			Set<String> localSystems = new HashSet<>();

			for(AggregatedDevice device: devices) {
				Map<String, String> deviceProperties = device.getProperties();

				deviceStatusMessageMap.put(device.getDeviceId(), deviceProperties.get(QSysReflectConstant.DEVICE_STATUS_MESSAGE));
				String deviceName = device.getDeviceName();
				if (deviceProperties.containsKey(QSysReflectConstant.SITE_NAME)) {
					deviceName = buildDeviceName(deviceSystem.getName(), deviceProperties.get(QSysReflectConstant.SITE_NAME), StringUtils.isNullOrEmpty(deviceName) ? QSysReflectConstant.UNDEFINED : deviceName);
				}

				Optional<AggregatedDevice> existingDevice = aggregatedDevicesMap.entrySet().stream().filter(ed -> Objects.equals(ed.getKey(), device.getDeviceId())).findFirst().map(Map.Entry::getValue);
				String retrievedSystemId = device.getDeviceId();
				if (existingDevice.isPresent()) {
					AggregatedDevice ed = existingDevice.get();
					ed.setProperties(new HashMap<>(deviceProperties));
					ed.setDeviceOnline(device.getDeviceOnline());
					ed.setDeviceName(deviceName);
					ed.setDeviceType(device.getDeviceType());
					ed.setDeviceMake(device.getDeviceMake());
				} else {
					device.setDeviceName(deviceName);
					aggregatedDevicesMap.put(retrievedSystemId, device);
				}
				localSystems.add(retrievedSystemId);

			}
			if (!lastSystemsRetrieved.containsKey(deviceId)) {
				lastSystemsRetrieved.put(deviceId, localSystems);
			} else {
				Set<String> missingSystems = new HashSet<>(lastSystemsRetrieved.get(deviceId));
				missingSystems.removeAll(localSystems);
				aggregatedDevicesMap.keySet().removeAll(missingSystems);
				// replace cached list with the actual latest systems retrieved
				lastSystemsRetrieved.put(deviceId, localSystems);
				missingSystems.forEach(deviceStatusMessageMap::remove);
			}

			if (logger.isDebugEnabled()) {
				logger.debug(String.format("New fetched aggregated device list: %s", aggregatedDevicesMap));
			}
		} catch (Exception e) {
			logger.error(String.format("Aggregated Device Data Retrieval-Error: %s", e.getMessage()), e);
		}
	}

	/**
	 * Get system information every 30 seconds
	 * API Endpoint: /systems
	 * Success: return list of systems within the organization
	 */
	public void retrieveSystemInfo() {
		// Retrieve system information every 30 seconds
		JsonNode systems;
		try {
			systems = this.fetchData(QSysReflectConstant.QSYS_URL_SYSTEMS, JsonNode.class);
		} catch (Exception e) {
			String errorMessage = String.format("System Information Data Retrieval-Error: %s", e.getMessage());
			systemRetrievalError = errorMessage;
			systemRetrievalLoginFailed = e instanceof FailedLoginException;
			logger.error(errorMessage, e);
			return;
		}
		// parse each system on its own: one system that can't be parsed doesn't discard the others
		List<SystemResponse> retrievedSystems = new ArrayList<>();
		for (int i = 0; i < systems.size(); i++) {
			JsonNode systemNode = systems.get(i);
			try {
				retrievedSystems.add(objectMapper.treeToValue(systemNode, SystemResponse.class));
			} catch (Exception e) {
				logger.warn(String.format("Unable to parse Q-SYS system %s (index %d), skipping it in this cycle",
						systemNode.path("id").asText("<no id>"), i), e);
			}
		}
		synchronized (systemResponse) {
			systemResponse.clear();
			systemResponse.addAll(retrievedSystems);
		}
		systemRetrievalError = null;
		systemRetrievalLoginFailed = false;
	}

	/**
	 * Populate data to statistics
	 *
	 * @param stats Map of monitored statistics
	 */
	private void populateSystemData(Map<String, String> stats) {
		try {
			if (!systemResponse.isEmpty()) {
				if (logger.isDebugEnabled()) {
					logger.debug("Populating system information data");
				}
				Map<String, String> deviceNameAndModelMap = new HashMap<>();
				publishedDevices.forEach((s, device) -> {
					if (device == null) {
						this.logger.warn("Found null AggregatedDevice in aggregatedDeviceList, skipping");
					} else {
						deviceNameAndModelMap.put(device.getDeviceName(), device.getDeviceModel());
					}
				});
				synchronized (systemResponse) {
					for (SystemResponse systemResponse : systemResponse) {
						stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.SYSTEM_ID.getName()), String.valueOf(systemResponse.getId()));
						stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.SYSTEM_CODE.getName()), valueOrNone(systemResponse.getCode()));
						stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.SYSTEM_STATUS.getName()), valueOrNone(systemResponse.getStatusString()));
						if (systemResponse.getNormalAlert() != null && systemResponse.getFaultAlert() != null && systemResponse.getUnknownAlert() != null && systemResponse.getWarningAlert() != null) {
							stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.ALERTS_NORMAL.getName()), String.valueOf(systemResponse.getNormalAlert()));
							stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.ALERTS_WARNING.getName()), String.valueOf(systemResponse.getWarningAlert()));
							stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.ALERTS_FAULT.getName()), String.valueOf(systemResponse.getFaultAlert()));
							stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.ALERTS_UNKNOWN.getName()), String.valueOf(systemResponse.getUnknownAlert()));
						}
						stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.DESIGN_NAME.getName()), valueOrNone(systemResponse.getDesignName()));
						stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.DESIGN_PLATFORM.getName()), valueOrNone(systemResponse.getDesignPlatform()));
						stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.UPTIME.getName()), handleNormalizeUptime(systemResponse.getUptime()));
						putUptimeMinutes(stats, String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.UPTIME_MIN.getName()), systemResponse.getUptime());
						stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.CORE_NAME.getName()), valueOrNone(systemResponse.getCoreName()));
						stats.put(String.format("%s#%s", systemResponse.getName(), QSysReflectSystemMetric.MODEL.getName()), valueOrNone(deviceNameAndModelMap.get(systemResponse.getCoreName())));
					}
				}
			}
		} catch (Exception e) {
			this.logger.error("Unable to populate system data.", e);
		}
	}


	/**
	 * Populate aggregator metadata - build date, version, uptime, system monitoring cycle, number of monitored devices in cache
	 *
	 * @param statistics to save regular statistics to
	 * @param dynamicStatistics to save dynamic statistics to
	 * */
	private void populateAdapterMetadata(Map<String, String> statistics, Map<String, String> dynamicStatistics) {
		statistics.put(QSysReflectConstant.ADAPTER_VERSION, adapterProperties.getProperty("adapter.version"));
		statistics.put(QSysReflectConstant.ADAPTER_BUILD_DATE, adapterProperties.getProperty("adapter.build.date"));

		long adapterUptime = System.currentTimeMillis() - adapterInitializationTimestamp;
		statistics.put(QSysReflectConstant.ADAPTER_UPTIME_MIN, String.valueOf(adapterUptime / (1000*60)));
		statistics.put(QSysReflectConstant.ADAPTER_UPTIME, normalizeUptime(adapterUptime/1000));
		try {
			statistics.put(QSysReflectConstant.SYSTEM_MONITORING_CYCLE, String.valueOf(getMonitoringRate()));
		} catch (NoSuchMethodError nsme) {
			logger.warn("Unsupported feature: getMonitoringRate isn't available on current Cloud Connector version.", nsme);
		}
		if (lastMonitoringCycleDuration != null) {
			dynamicStatistics.put(QSysReflectConstant.LAST_MONITORING_CYCLE_DURATION_S, String.valueOf(lastMonitoringCycleDuration));
		}
		dynamicStatistics.put(QSysReflectConstant.MONITORED_DEVICES_TOTAL, String.valueOf(publishedDevices.size()));
	}

	/**
	 * Filter the list of aggregated devices based on filter option in Adapter Properties
	 */
	private void applyAggregatedDeviceFiltering() {
		populateDeviceStatusMessage();
		filterDeviceModel();
		populateFilter(filterDeviceStatusMessage, device -> device.getProperties().get(QSysReflectConstant.DEVICE_STATUS_MESSAGE));
		populateFilter(filterType, AggregatedDevice::getDeviceType);

		aggregatedDevicesMap.values().removeIf(deviceEntry -> QSysReflectConstant.PROCESSOR.equalsIgnoreCase(deviceEntry.getDeviceType()));
	}

	/**
	 * Filter list of aggregated devices by the name of system
	 */
	private void filterBySystemName() {
		systemResponseFilterList.clear();
		if (!StringUtils.isNullOrEmpty(filterSystemName) && !QSysReflectConstant.DOUBLE_QUOTES.equals(filterSystemName)) {
			List<String> filterSystemNameValues = handleListExtractFilter(filterSystemName);
			if (logger.isDebugEnabled()) {
				logger.debug(String.format("Applying system name filter with values(s): %s", filterSystemName));
			}
			List<SystemResponse> filteredSystemResponse = new ArrayList<>();
			synchronized (systemResponse) {
				for (SystemResponse systemResponse : systemResponse) {
					for (String systemName : filterSystemNameValues) {
						if (systemName.equals(systemResponse.getName())) {
							filteredSystemResponse.add(systemResponse);
						}
					}
				}
			}
			systemResponseFilterList.addAll(filteredSystemResponse);
			if (systemResponseFilterList.isEmpty()) {
				aggregatedDevicesMap.clear();
			}
		}
	}

	/**
	 * Uptime is received in seconds, need to normalize it and make it human-readable, like
	 * 1 day(s) 5 hour(s) 12 minute(s) 55 minute(s)
	 * Incoming parameter is may have a decimal point, so in order to safely process this - it's rounded first.
	 * We don't need to add a segment of time if it's 0.
	 *
	 * @param uptimeSeconds value in seconds
	 * @return string value of format 'x day(s) x hour(s) x minute(s) x minute(s)'
	 * @author Maksym.Rossiytsev
	 */
	private String normalizeUptime(long uptimeSeconds) {
		StringBuilder normalizedUptime = new StringBuilder();
		long seconds = uptimeSeconds % 60;
		long minutes = uptimeSeconds % 3600 / 60;
		long hours = uptimeSeconds % 86400 / 3600;
		long days = uptimeSeconds / 86400;

		if (days > 0) {
			normalizedUptime.append(days).append(" d ");
		}
		if (hours > 0) {
			normalizedUptime.append(hours).append(" hr ");
		}
		if (minutes > 0) {
			normalizedUptime.append(minutes).append(" min ");
		}
		if (seconds > 0) {
			normalizedUptime.append(seconds).append(" sec");
		}
		return normalizedUptime.toString().trim();
	}

	/**
	 * Handle long uptime to human-readable string
	 *
	 * @param uptime uptime return by the API
	 * @return human-readable uptime string
	 */
	private String handleNormalizeUptime(Long uptime) {
		if (uptime == null) {
			return QSysReflectConstant.NONE;
		}
		long timeDiff = (System.currentTimeMillis() - uptime) / 1000;
		return timeDiff > 0 ? normalizeUptime(timeDiff) : QSysReflectConstant.NONE;
	}

	/**
	 * Value for a statistic: the value, or N/A when the system doesn't report it.
	 *
	 * @param value value reported by Q-SYS Reflect
	 * @return value or N/A
	 */
	private static Long parseTimestamp(String value) {
		if (StringUtils.isNullOrEmpty(value)) {
			return null;
		}
		try {
			return Long.parseLong(value);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static String valueOrNone(String value) {
		return StringUtils.isNullOrEmpty(value) ? QSysReflectConstant.NONE : value;
	}

	/**
	 * Put the uptime in whole minutes, the numeric counterpart of an uptime property. Skipped when the start time is
	 * unknown or in the future.
	 *
	 * @param properties properties to put the value to
	 * @param name property name
	 * @param startTimestamp start time reported by Q-SYS Reflect, in epoch milliseconds
	 */
	private static void putUptimeMinutes(Map<String, String> properties, String name, Long startTimestamp) {
		if (startTimestamp == null) {
			return;
		}
		long minutes = (System.currentTimeMillis() - startTimestamp) / 60000;
		if (minutes >= 0) {
			properties.put(name, String.valueOf(minutes));
		}
	}

	/**
	 * Check API token validation
	 *
	 * @return boolean
	 */
	private boolean checkValidApiToken() {
		return !StringUtils.isNullOrEmpty(apiToken);
	}

	/**
	 * Split name (separated by commas) to array
	 *
	 * @param filterName the filterName is name filter
	 * @return list string
	 */
	private List<String> handleListExtractFilter(String filterName) {
		try {
			List<String> resultList = new ArrayList<>();
			String[] listName = filterName.split(QSysReflectConstant.COMMA);
			for (int i = 0; i < listName.length; i++) {
				listName[i] = listName[i].trim();
			}
			Collections.addAll(resultList, listName);
			return resultList;
		} catch (Exception e) {
			throw new IllegalArgumentException("Fail to split string, input from adapter properties is wrong", e);
		}
	}

	/**
	 * Fetches data from the given URL and maps the response to the specified class type.
	 *
	 * @param url the endpoint URL to fetch data from
	 * @param clazz the class type to map the response to
	 * @param <T> the type of the expected response
	 * @return an instance of the specified class containing the mapped response data
	 * @throws FailedLoginException if Q-SYS Reflect rejects the API token
	 * @throws ResourceNotReachableException if the request fails or the response cannot be processed
	 */
	private <T> T fetchData(String url, Class<T> clazz) throws FailedLoginException {
		try {
			return this.doGet(url.replace("//", "/"), clazz);
		} catch (FailedLoginException e) {
			throw e;
		} catch (Exception e) {
			throw new ResourceNotReachableException(String.format("Failed to request to the API: %s", e.getMessage()), e);
		}
	}

	/**
	 * Build device name based on N initial entries. If 2 consecutive entries are identical - they are shrinked
	 * down to a single entry. So that DeviceXXX:DeviceXXX:DeviceXXX turns into DeviceXXX, and
	 * DeviceYYY:DeviceXXX:DeviceXXX turns into DeviceYYY:DeviceXXX.
	 *
	 * @param segments initial name segments to build name from
	 * @return compiled device name in String format
	 * */
	private String buildDeviceName(String... segments) {
		if (segments == null || segments.length == 0) {
			return "";
		}

		List<String> result = new ArrayList<>();
		String previous = null;

		for (String segment : segments) {
			if (StringUtils.isNullOrEmpty(segment)) {
				continue;
			}
			if (!Objects.equals(segment, previous)) {
				result.add(segment);
				previous = segment;
			}
		}

		return String.join(": ", result);
	}
}