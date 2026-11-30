package com.limelight.nvstream.http;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;

import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import okhttp3.Call;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

public class NvHTTPPortDiscoveryTest {
    private final MockWebServer server = new MockWebServer();
    private NvHTTP client;

    @Before public void startServer() throws IOException {
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        client = new NvHTTP(new ComputerDetails.AddressTuple("127.0.0.1", server.getPort()), 0, "client", null,
                NvHTTPPairingTest.NO_CLIENT_CERTIFICATE, new NvHTTP.PairingObserver() {
                    public void onCallStart(Call call) {}
                    public void onPinRequestSent() { throw new AssertionError(); }
                });
    }

    @After public void stopServer() { server.close(); }

    private static MockResponse serverInfo(String fields) {
        return new MockResponse.Builder()
                .body("<root status_code=\"200\"><appversion>7.1</appversion>" + fields + "</root>").build();
    }

    @Test public void retryDiscoversTheCustomPortAfterAHostRestart() throws Exception {
        server.enqueue(new MockResponse.Builder().body("<root status_code=\"503\"/>").build());
        server.enqueue(new MockResponse.Builder().body("<root status_code=\"401\"/>").build());
        server.enqueue(new MockResponse.Builder().code(401).build());
        server.enqueue(serverInfo("<HttpsPort>49484</HttpsPort>"));

        for (int status : new int[]{503, 401, 401}) {
            IOException discovery = assertThrows(IOException.class, () -> client.getHttpsUrl(true));
            assertFalse(discovery instanceof HostHttpResponseException);
            assertEquals(status, ((HostHttpResponseException) discovery.getCause()).getErrorCode());
        }
        assertEquals(49484, client.getHttpsUrl(true).port());
        assertEquals(49484, client.getHttpsUrl(true).port());
        assertEquals(4, server.getRequestCount());
    }

    @Test public void explicitInvalidPortsAreNeverUsedAsADestination() throws Exception {
        for (String invalid : new String[]{"0", "65536", "oops", ""}) {
            server.enqueue(serverInfo("<HttpsPort>" + invalid + "</HttpsPort>"));
            assertThrows(IOException.class, () -> client.getHttpsUrl(true));
        }
        server.enqueue(serverInfo(""));
        assertEquals(47984, client.getHttpsUrl(true).port());
    }

    @Test public void incompleteServerInfoIsNotALegacyHostWithADefaultPort() throws Exception {
        for (String invalid : new String[]{"<html/>", "<root status_code=\"200\"/>",
                "<root status_code=\"200\"><appversion>7.1</appversion>"}) {
            server.enqueue(new MockResponse.Builder().body(invalid).build());
            assertThrows(IOException.class, () -> client.getHttpsUrl(true));
        }
        server.enqueue(serverInfo("<HttpsPort>49484</HttpsPort>"));
        assertEquals(49484, client.getHttpsUrl(true).port());
    }
}
