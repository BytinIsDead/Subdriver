package com.subdriver.discovery;

import com.subdriver.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import java.io.IOException;
import java.net.InetAddress;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Advertises the Subdriver HTTP server on the local network with DNS-SD (mDNS).
 * Backflow browses for {@link #SERVICE_TYPE}, resolves host and port, and reads the TXT record.
 */
public final class MdnsAdvertiser implements AutoCloseable {
    public static final String SERVICE_TYPE = "_subdriver._tcp.local.";
    public static final String SERVICE_NAME = "Subdriver";

    private static final Logger log = LoggerFactory.getLogger(MdnsAdvertiser.class);

    private final JmDNS jmDNS;
    private final ServiceInfo serviceInfo;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private MdnsAdvertiser(JmDNS jmDNS, ServiceInfo serviceInfo) {
        this.jmDNS = jmDNS;
        this.serviceInfo = serviceInfo;
    }

    public static MdnsAdvertiser start(String bindHost, int port) throws IOException {
        InetAddress address = advertisementAddress(bindHost);
        JmDNS jmDNS = address == null ? JmDNS.create() : JmDNS.create(address);
        ServiceInfo info = serviceInfo(port);
        try {
            jmDNS.registerService(info);
        } catch (IOException | RuntimeException e) {
            try {
                jmDNS.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        log.info("Advertising {} as \"{}\" on port {} ({})",
                SERVICE_TYPE, info.getName(), port, describe(address));
        return new MdnsAdvertiser(jmDNS, info);
    }

    static ServiceInfo serviceInfo(int port) {
        return ServiceInfo.create(SERVICE_TYPE, SERVICE_NAME, port, 0, 0, txtRecord());
    }

    static Map<String, String> txtRecord() {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("version", AppConfig.VERSION);
        props.put("scheme", "http");
        props.put("api", "/subdriver/api");
        props.put("health", "/healthz");
        props.put("riff", "/riff/v1");
        props.put("admin", "/admin");
        return Collections.unmodifiableMap(props);
    }

    private static InetAddress advertisementAddress(String bindHost) throws IOException {
        if (bindHost == null || bindHost.isBlank()) {
            return null;
        }
        InetAddress address = InetAddress.getByName(bindHost);
        if (address.isAnyLocalAddress()) {
            return null;
        }
        if (address.isLoopbackAddress()) {
            throw new IOException("bind address " + bindHost + " is loopback; other devices cannot reach it");
        }
        return address;
    }

    private static String describe(InetAddress address) {
        return address == null ? "automatic interface" : address.getHostAddress();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            jmDNS.unregisterService(serviceInfo);
        } catch (RuntimeException e) {
            log.warn("Could not send mDNS goodbye for {}", SERVICE_NAME, e);
        }
        try {
            jmDNS.close();
        } catch (IOException e) {
            log.warn("Could not close the mDNS advertiser", e);
        }
    }
}
