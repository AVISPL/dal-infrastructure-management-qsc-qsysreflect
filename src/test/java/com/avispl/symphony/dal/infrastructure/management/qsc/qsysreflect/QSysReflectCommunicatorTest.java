/*
 * Copyright (c) 2022 AVI-SPL, Inc. All Rights Reserved.
 */
package com.avispl.symphony.dal.infrastructure.management.qsc.qsysreflect;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import javax.security.auth.login.FailedLoginException;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.avispl.symphony.api.dal.dto.monitor.ExtendedStatistics;
import com.avispl.symphony.api.dal.dto.monitor.aggregator.AggregatedDevice;
import com.avispl.symphony.api.dal.error.ResourceNotReachableException;
import com.avispl.symphony.dal.communicator.HttpCommunicator.AuthenticationScheme;

/**
 * Unit test for {@link QSysReflectCommunicator}.
 * Test monitoring data with all systems and aggregator device
 *
 * @author Ivan, Harry
 * @version 2.0.0
 * @since 2.0.0
 */
class QSysReflectCommunicatorTest {
	static QSysReflectCommunicator qSysReflectCommunicator;
	private static final int HTTP_PORT = 8099;
	private static final int HTTPS_PORT = 8443;
	private static final String HOST_NAME = "127.0.0.1";
	private static final String PROTOCOL = "http";

	private WireMockServer wireMockServer;

	@BeforeEach
	public void init() throws Exception {
		wireMockServer = new WireMockServer(options().port(HTTP_PORT).httpsPort(HTTPS_PORT)
				.bindAddress(HOST_NAME));
		wireMockServer.start();
		qSysReflectCommunicator = new QSysReflectCommunicator();
		qSysReflectCommunicator.setTrustAllCertificates(false);
		qSysReflectCommunicator.setProtocol(PROTOCOL);
		qSysReflectCommunicator.setPort(wireMockServer.port());
		qSysReflectCommunicator.setHost(HOST_NAME);
		qSysReflectCommunicator.setContentType("application/json");
		qSysReflectCommunicator.setPassword("token");
		qSysReflectCommunicator.init();
		qSysReflectCommunicator.authenticate();
	}

	@AfterEach
	void stopWireMockRule() {
		qSysReflectCommunicator.destroy();
		wireMockServer.stop();
	}

	/**
	 * Test getMultipleStatistics get all current system
	 * Expect getMultipleStatistics successfully with three systems
	 */
	@Tag("Mock")
	@Test
	public void testGetMultipleStatistics() throws Exception {
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		ExtendedStatistics extendedStatistics = (ExtendedStatistics) qSysReflectCommunicator.getMultipleStatistics().get(0);
		Map<String, String> stats = extendedStatistics.getStatistics();
		assertEquals(40, stats.size());

		assertEquals("9468", stats.get("AVISPL Test Core110f" + "#" + "SystemID"));
		assertEquals("3-440F59FA6034C59670FF3C0928929607", stats.get("AVISPL Test Core110f" + "#" + "SystemCode"));
		assertEquals("Running", stats.get("AVISPL Test Core110f" + "#" + "SystemStatus"));
		assertEquals("15", stats.get("AVISPL Test Core110f" + "#" + "AlertsNormal"));
		assertEquals("0", stats.get("AVISPL Test Core110f" + "#" + "AlertsWarning"));
		assertEquals("0", stats.get("AVISPL Test Core110f" + "#" + "AlertsFault"));
		assertEquals("0", stats.get("AVISPL Test Core110f" + "#" + "AlertsUnknown"));
		assertEquals("CeeSalt_TestCore_v3.1", stats.get("AVISPL Test Core110f" + "#" + "DesignName"));
		assertEquals("Core 110f", stats.get("AVISPL Test Core110f" + "#" + "DesignPlatform"));
		assertEquals("CeeSalt-Core110f", stats.get("AVISPL Test Core110f" + "#" + "CoreName"));

		assertEquals("10028", stats.get("Base Classroom Updated v7" + "#" + "SystemID"));
		assertEquals("3-06AC3AB31F07DD0118B29EE65183499E", stats.get("Base Classroom Updated v7" + "#" + "SystemCode"));
		assertEquals("Running", stats.get("Base Classroom Updated v7" + "#" + "SystemStatus"));
		assertEquals("8", stats.get("Base Classroom Updated v7" + "#" + "AlertsNormal"));
		assertEquals("0", stats.get("Base Classroom Updated v7" + "#" + "AlertsWarning"));
		assertEquals("2", stats.get("Base Classroom Updated v7" + "#" + "AlertsFault"));
		assertEquals("0", stats.get("Base Classroom Updated v7" + "#" + "AlertsUnknown"));
		assertEquals("Base Classroom Updated v7", stats.get("Base Classroom Updated v7" + "#" + "DesignName"));
		assertEquals("NV-32-H (Core Mode)", stats.get("Base Classroom Updated v7" + "#" + "DesignPlatform"));
		assertEquals("nv-32-h-e159", stats.get("Base Classroom Updated v7" + "#" + "CoreName"));
	}

	/**
	 * Test request URLs built from the base URI and the endpoint paths (dal-commons joins them with "/")
	 * Expect /systems, /cores and /systems/{id}/items are requested without "//" after the base URI
	 */
	@Tag("Mock")
	@Test
	void testRequestUrlsHaveNoDoubleSlash() throws Exception {
		List<String> requestUrls = Collections.synchronizedList(new ArrayList<>());
		QSysReflectCommunicator communicator = new QSysReflectCommunicator() {
			@Override
			protected <Response> Response doGet(String uri, Class<Response> responseClass) throws Exception {
				requestUrls.add(getBaseUri() + "/" + uri);
				return super.doGet(uri, responseClass);
			}
		};
		communicator.setProtocol(PROTOCOL);
		communicator.setHost(HOST_NAME);
		communicator.setPort(wireMockServer.port());
		communicator.setPassword("token");
		communicator.init();
		try {
			communicator.retrieveMultipleStatistics();
			long deadline = System.currentTimeMillis() + 15000;
			while (System.currentTimeMillis() < deadline && requestUrls.stream().noneMatch(url -> url.endsWith("/items"))) {
				Thread.sleep(200);
			}
			assertTrue(requestUrls.contains("/api/public/v0/systems"), "Request URLs: " + requestUrls);
			assertTrue(requestUrls.stream().noneMatch(url -> url.contains("//")), "Request URLs: " + requestUrls);
		} finally {
			communicator.destroy();
		}
	}

	/**
	 * Test retrieveMultipleStatistics
	 * Expect retrieveMultipleStatistics successfully with five aggregator device
	 */
	@Tag("Mock")
	@Test
	public void testGetAggregatorData() throws Exception {
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertEquals(26, aggregatedDeviceList.size());
		assertTrue(models(aggregatedDeviceList).containsAll(Arrays.asList("Core 510i", "Core 110", "AC-32-H (Core Mode)", "NV-32-H (Core Mode)")));
	}

	/**
	 * Test retrieveMultipleStatistics with FilterModelName is running
	 * Expect retrieveMultipleStatistics successfully with aggregator device running
	 */
	@Tag("Mock")
	@Test
	void testFilterStatusMessageIsRunning() throws Exception {
		qSysReflectCommunicator.setFilterDeviceStatusMessage("Running");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertEquals(new HashSet<>(Arrays.asList("Core 510i", "Core 110", "NV-32-H (Core Mode)")), new HashSet<>(models(aggregatedDeviceList)));
	}

	/**
	 * Test retrieveMultipleStatistics with FilterModelName
	 * Expect retrieveMultipleStatistics successfully with AggregatorData
	 */
	@Tag("Mock")
	@Test
	void testFilterModelName() throws Exception {
		qSysReflectCommunicator.setFilterModel("Core 110f,Core 510i");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertEquals(Collections.singletonList("Core 510i"), models(aggregatedDeviceList));
	}

	/**
	 * Test retrieveMultipleStatistics with listDeviceId
	 * Expect retrieveMultipleStatistics with listDeviceId successfully
	 */
	@Tag("Mock")
	@Test
	void testRetrieveMultipleStatisticsWithListDeviceId() throws Exception {
//		List<String> deviceList = new ArrayList<>();
//		deviceList.add("9440");
//		deviceList.add("11928");
//		qSysReflectCommunicator.retrieveMultipleStatistics(deviceList);
		qSysReflectCommunicator.setDeviceMetaDataRetrievalTimeout(30000);
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();

		AggregatedDevice aggregatedDevice = aggregatedDeviceList.stream().filter(device -> device.getDeviceId().equals("9440")).findAny().get();
		assertEquals("9440", aggregatedDevice.getDeviceId());
		assertEquals("3-3F23AA07A6C4E22F526A88C3A5B0D217", aggregatedDevice.getSerialNumber());
		assertEquals("Running", aggregatedDevice.getProperties().get("DeviceStatusMessage"));
		assertEquals("9.2.1-2110.001", aggregatedDevice.getProperties().get("FirmwareVersion"));
		assertEquals("Schaumburg Office", aggregatedDevice.getProperties().get("SiteName"));
		assertEquals("Core 510i", aggregatedDevice.getDeviceModel());
		assertEquals("CHI-MillPark-DSP01", aggregatedDevice.getDeviceName());

		AggregatedDevice core110 = aggregatedDeviceList.stream().filter(device -> device.getDeviceId().equals("11928")).findAny().get();
		assertEquals("3-440F59FA6034C59670FF3C0928929607", core110.getSerialNumber());
		assertEquals("Running", core110.getProperties().get("DeviceStatusMessage"));
		assertEquals("AVI-SPL-LAB", core110.getProperties().get("SiteName"));
		assertEquals("Core 110", core110.getDeviceModel());
		assertEquals("AVISPL Test Core110f: AVI-SPL-LAB: CeeSalt-Core110f", core110.getDeviceName());
	}

	/**
	 * Test retrieveMultipleStatistics with FilterModelName not exists or empty
	 * Expect retrieveMultipleStatistics is empty
	 */
	@Tag("Mock")
	@Test
	void testFilterModelNameNotExists() throws Exception {
		qSysReflectCommunicator.setFilterModel(",Core 100");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertTrue(aggregatedDeviceList.isEmpty());
		assertEquals(0, aggregatedDeviceList.size());
	}

	/**
	 * Test retrieveMultipleStatistics with listDeviceId not exits
	 * Expect retrieveMultipleStatistics is empty
	 */
	@Tag("Mock")
	@Test
	void testRetrieveMultipleStatisticsWithListDeviceIdIsNotExists() throws Exception {
		List<String> deviceList = new ArrayList<>();
		deviceList.add("94400");
		qSysReflectCommunicator.retrieveMultipleStatistics(deviceList);
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics(deviceList);
		assertTrue(aggregatedDeviceList.isEmpty());
		assertEquals(0, aggregatedDeviceList.size());
	}

	/**
	 * Test retrieveMultipleStatistics with FilterModelName is Idle: no device installed
	 * Expect retrieveMultipleStatistics successfully with aggregator device
	 */
	@Tag("Mock")
	@Test
	void testFilterStatusMessageNoDeviceInstalled() throws Exception {
		qSysReflectCommunicator.setFilterDeviceStatusMessage("Idle: no device installed");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertFalse(aggregatedDeviceList.isEmpty());
		assertEquals(1, aggregatedDeviceList.size());
		assertEquals("AC-32-H (Core Mode)", aggregatedDeviceList.get(0).getDeviceModel());
	}

	/**
	 * Test retrieveMultipleStatistics with Device metadata retrieval timeout
	 * Expect retrieveMultipleStatistics with listDeviceId successfully
	 */
	@Tag("Mock")
	@Test
	void testRetrieveMultipleStatisticsWithDeviceMetaDataRetrievalTimeout() throws Exception {
		List<String> deviceList = new ArrayList<>();
		deviceList.add("9440");
		qSysReflectCommunicator.retrieveMultipleStatistics(deviceList);
		qSysReflectCommunicator.setDeviceMetaDataRetrievalTimeout(30000);
		Thread.sleep(30000);
		qSysReflectCommunicator.retrieveMultipleStatistics(deviceList);
		Thread.sleep(30000);
		qSysReflectCommunicator.retrieveMultipleStatistics(deviceList);
		Thread.sleep(30000);
		qSysReflectCommunicator.retrieveMultipleStatistics(deviceList);
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics(deviceList);

		AggregatedDevice aggregatedDevice = aggregatedDeviceList.get(0);
		assertEquals("9440", aggregatedDevice.getDeviceId());
		assertEquals("3-3F23AA07A6C4E22F526A88C3A5B0D217", aggregatedDevice.getSerialNumber());
		assertEquals("Running", aggregatedDevice.getProperties().get("DeviceStatusMessage"));
		assertEquals("9.2.1-2110.001", aggregatedDevice.getProperties().get("FirmwareVersion"));
		assertEquals("Schaumburg Office", aggregatedDevice.getProperties().get("SiteName"));
		assertEquals("Core 510i", aggregatedDevice.getDeviceModel());
		assertEquals("CHI-MillPark-DSP01", aggregatedDevice.getDeviceName());
	}

	/**
	 * Test getMultipleStatistics with invalid authentication
	 * Expect getMultipleStatistics failed
	 */
	@Tag("RealDevice")
	@Test
	void testEnterTokenNotCorrect() throws Exception {
		qSysReflectCommunicator.destroy();
		qSysReflectCommunicator.setTrustAllCertificates(false);
		qSysReflectCommunicator.setProtocol("https");
		qSysReflectCommunicator.setContentType("application/json");
		qSysReflectCommunicator.setHost("reflect.qsc.com");
		qSysReflectCommunicator.setPort(443);
		qSysReflectCommunicator.setAuthenticationScheme(AuthenticationScheme.Basic);
		qSysReflectCommunicator.setLogin("tokenString");
		qSysReflectCommunicator.setPassword("");
		qSysReflectCommunicator.init();
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		assertThrows(Exception.class, () -> qSysReflectCommunicator.getMultipleStatistics(), "Expect fail here due to api token not correct");
	}

	/**
	 * Test getMultipleStatistics with invalid authentication
	 * Expect getMultipleStatistics failed
	 */
	@Tag("RealDevice")
	@Test
	void testEnterTokenIsEmpty() throws Exception {
		qSysReflectCommunicator.destroy();
		qSysReflectCommunicator.setTrustAllCertificates(false);
		qSysReflectCommunicator.setProtocol("https");
		qSysReflectCommunicator.setContentType("application/json");
		qSysReflectCommunicator.setHost("reflect.qsc.com");
		qSysReflectCommunicator.setPort(443);
		qSysReflectCommunicator.setAuthenticationScheme(AuthenticationScheme.Basic);
		qSysReflectCommunicator.setLogin("tokenString");
		qSysReflectCommunicator.setPassword("");
		// Worker thread won't be initialized due to API token is empty
		qSysReflectCommunicator.init();
		qSysReflectCommunicator.retrieveMultipleStatistics();
		assertThrows(FailedLoginException.class, () -> qSysReflectCommunicator.getMultipleStatistics(), "Expect fail here due to api token is empty");
	}

	/**
	 * Test getMultipleStatistics get all current system with real device
	 * Expect getMultipleStatistics successfully with three systems
	 */
	@Tag("RealDevice")
	@Test
	void testGetMultipleStatisticsWithRealDevice() throws Exception {
		qSysReflectCommunicator.destroy();
		qSysReflectCommunicator.setTrustAllCertificates(false);
		qSysReflectCommunicator.setProtocol("https");
		qSysReflectCommunicator.setContentType("application/json");
		qSysReflectCommunicator.setHost("reflect.qsc.com");
		qSysReflectCommunicator.setPort(443);
		qSysReflectCommunicator.setAuthenticationScheme(AuthenticationScheme.Basic);
		qSysReflectCommunicator.setLogin("tokenString");
		qSysReflectCommunicator.setPassword("");
		qSysReflectCommunicator.init();
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		ExtendedStatistics extendedStatistics = (ExtendedStatistics) qSysReflectCommunicator.getMultipleStatistics().get(0);
		Map<String, String> stats = extendedStatistics.getStatistics();
		assertEquals(32, stats.size());

		assertEquals("10028", stats.get("ExecutiveRoomCore-01" + "#" + "SystemID"));
		assertEquals("3-06AC3AB31F07DD0118B29EE65183499E", stats.get("ExecutiveRoomCore-01" + "#" + "SystemCode"));

		assertEquals("10549", stats.get("CeeSalt-Core110f" + "#" + "SystemID"));
		assertEquals("3-440F59FA6034C59670FF3C0928929607", stats.get("CeeSalt-Core110f" + "#" + "SystemCode"));

		assertEquals("10577", stats.get("Millennium Park" + "#" + "SystemID"));
		assertEquals("3-3F23AA07A6C4E22F526A88C3A5B0D217", stats.get("Millennium Park" + "#" + "SystemCode"));
	}

	/**
	 * Test retrieveMultipleStatistics with FilterSystemName
	 *
	 * Expect retrieveMultipleStatistics successfully with system name is AVISPL Test Core110f and aggregatedDeviceList is 17
	 */
	@Tag("Mock")
	@Test
	void testFilterSystemName() throws Exception {
		qSysReflectCommunicator.setFilterSystemName("AVISPL Test Core110f");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertEquals(13, aggregatedDeviceList.size());
		for (AggregatedDevice aggregatedDevice : aggregatedDeviceList) {
			if (aggregatedDevice.getDeviceName().equals("CHI-MillPark-DSP01")) {
				Map<String, String> stats = aggregatedDevice.getProperties();
				assertEquals("Core", aggregatedDevice.getDeviceType());
				assertEquals("829", stats.get("SiteID"));
				assertEquals("Schaumburg Office", stats.get("SiteName"));
				assertEquals("9.2.1-2110.001", stats.get("FirmwareVersion"));
				assertEquals("Running", stats.get("DeviceStatusMessage"));
			}
		}
	}

	/**
	 * Test retrieveMultipleStatistics with FilterSystemName
	 *
	 * Expect retrieveMultipleStatistics with the name system not exist and list AggregatedDevice is empty
	 */
	@Tag("Mock")
	@Test
	void testFilterSystemNameNotExitByName() throws Exception {
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);

		qSysReflectCommunicator.setFilterSystemName("System");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertTrue(aggregatedDeviceList.isEmpty());
	}

	/**
	 * Test retrieveMultipleStatistics with filterType
	 *
	 * Expect retrieveMultipleStatistics with type of device is camera
	 */
	@Tag("Mock")
	@Test
	void testFilterTypeIsCamera() throws Exception {
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);

		qSysReflectCommunicator.setFilterType("Camera");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertEquals(3, aggregatedDeviceList.size());
		for (AggregatedDevice aggregatedDevice : aggregatedDeviceList) {
			assertEquals("Camera", aggregatedDevice.getDeviceType());
			for (String metadata : Arrays.asList("DeviceType", "DeviceModel", "DeviceName", "DeviceID", "Manufacturer")) {
				assertFalse(aggregatedDevice.getProperties().containsKey(metadata), metadata + " is device metadata, not a property");
			}
		}
	}

	/**
	 * Test retrieveMultipleStatistics with filterSystemName and filterType
	 *
	 * Expect retrieveMultipleStatistics with the name system not exist and list AggregatedDevice is empty
	 */
	@Tag("Mock")
	@Test
	void testFilterSystemNameExitAndFilterTypeNotExit() throws Exception {
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);

		qSysReflectCommunicator.setFilterType("Camera");
		qSysReflectCommunicator.setFilterSystemName("System 01");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertTrue(aggregatedDeviceList.isEmpty());
	}

	/**
	 * Test retrieveMultipleStatistics with filterSystemName and filterType
	 *
	 * Expect retrieveMultipleStatistics successfully with aggregatedDeviceList is 3
	 */
	@Tag("Mock")
	@Test
	void testFilterTypeAndFilterModel() throws Exception {
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);

		qSysReflectCommunicator.setFilterType("Core,Camera");
		qSysReflectCommunicator.setFilterModel("PTZ-12x72");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertEquals(2, aggregatedDeviceList.size());
		for (AggregatedDevice aggregatedDevice : aggregatedDeviceList) {
			assertEquals("Camera", aggregatedDevice.getDeviceType());
			assertEquals("PTZ-12x72", aggregatedDevice.getDeviceModel());
		}
	}

	/**
	 * Test getMultipleStatistics with filterDeviceStatusMessage, filterModel and filterSystemName
	 *
	 * Expect getMultipleStatistics successfully with three filter
	 */
	@Tag("RealDevice")
	@Test
	void testFilterTypeAndSystemNameAndMessageWithRealDevice() throws Exception {
		qSysReflectCommunicator.destroy();
		qSysReflectCommunicator.setTrustAllCertificates(false);
		qSysReflectCommunicator.setProtocol("https");
		qSysReflectCommunicator.setContentType("application/json");
		qSysReflectCommunicator.setHost("reflect.qsc.com");
		qSysReflectCommunicator.setPort(443);
		qSysReflectCommunicator.setAuthenticationScheme(AuthenticationScheme.Basic);
		qSysReflectCommunicator.setLogin("tokenString");
		qSysReflectCommunicator.setPassword("");
		qSysReflectCommunicator.init();
		qSysReflectCommunicator.setFilterModel("Generic AV Source, TSC-116-G2abc");
		qSysReflectCommunicator.setFilterDeviceStatusMessage("Missing, OK,Not Present");
		qSysReflectCommunicator.setFilterSystemName("ExecutiveRoomCore-01, CeeSalt-Core110f");
		qSysReflectCommunicator.retrieveMultipleStatistics();
		Thread.sleep(30000);
		List<AggregatedDevice> aggregatedDeviceList = qSysReflectCommunicator.retrieveMultipleStatistics();
		assertEquals(3, aggregatedDeviceList.size());
		for (AggregatedDevice aggregatedDevice : aggregatedDeviceList) {
			assertEquals("AV Source", aggregatedDevice.getDeviceType());
			assertEquals("Generic AV Source", aggregatedDevice.getDeviceModel());
		}
	}

	/**
	 * SYAL-4037: a failed system retrieval stays reported until a retrieval succeeds, and a system without status,
	 * design or core doesn't fail the others.
	 */
	@Tag("Mock")
	@Test
	void testSystemRetrievalErrors() throws Exception {
		QSysReflectCommunicator communicator = new QSysReflectCommunicator();
		communicator.setProtocol(PROTOCOL);
		communicator.setHost(HOST_NAME);
		communicator.setPort(wireMockServer.port());
		communicator.setPassword("token");
		communicator.init();
		try {
			wireMockServer.stubFor(get(urlEqualTo("/api/public/v0/systems")).willReturn(aResponse().withStatus(500)));
			communicator.retrieveSystemInfo();
			assertThrows(ResourceNotReachableException.class, communicator::getMultipleStatistics);
			assertThrows(ResourceNotReachableException.class, communicator::getMultipleStatistics);

			wireMockServer.stubFor(get(urlEqualTo("/api/public/v0/systems")).willReturn(aResponse().withStatus(200)
					.withHeader("Content-Type", "application/json")
					.withBody("[{\"id\": 2, \"name\": \"No design\"}, {\"id\": 1, \"name\": \"Valid\", \"design\": {\"name\": \"Design\"}}]")));
			communicator.retrieveSystemInfo();
			Map<String, String> stats = ((ExtendedStatistics) communicator.getMultipleStatistics().get(0)).getStatistics();
			assertEquals("1", stats.get("Valid#SystemID"));
			assertEquals("2", stats.get("No design#SystemID"));
		} finally {
			communicator.destroy();
		}
	}

	/**
	 * A rejected API token is a login error, not an API error.
	 */
	@Tag("Mock")
	@Test
	void testRejectedTokenIsLoginError() throws Exception {
		QSysReflectCommunicator communicator = new QSysReflectCommunicator();
		communicator.setProtocol(PROTOCOL);
		communicator.setHost(HOST_NAME);
		communicator.setPort(wireMockServer.port());
		communicator.setPassword("wrong-token");
		communicator.init();
		try {
			wireMockServer.stubFor(get(urlEqualTo("/api/public/v0/systems")).willReturn(aResponse().withStatus(401)
					.withHeader("Content-Type", "application/json").withBody("{\"message\":\"Unauthorized\"}")));
			communicator.retrieveSystemInfo();
			assertThrows(FailedLoginException.class, communicator::getMultipleStatistics);
		} finally {
			communicator.destroy();
		}
	}

	private static List<String> models(List<AggregatedDevice> devices) {
		List<String> models = new ArrayList<>();
		devices.forEach(device -> models.add(device.getDeviceModel()));
		return models;
	}
}
