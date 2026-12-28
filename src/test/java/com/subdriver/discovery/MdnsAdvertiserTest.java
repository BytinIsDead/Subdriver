package com.subdriver.discovery;

import com.subdriver.config.AppConfig;
import org.junit.jupiter.api.Test;

import javax.jmdns.ServiceInfo;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MdnsAdvertiserTest {
    @Test
    void serviceRecordTellsBackflowHowToReachSubdriver() {
        ServiceInfo info = MdnsAdvertiser.serviceInfo(8080);

        assertEquals("_subdriver._tcp.local.", info.getType());
        assertEquals("Subdriver", info.getName());
        assertEquals(8080, info.getPort());
        assertEquals(AppConfig.VERSION, info.getPropertyString("version"));
        assertEquals("http", info.getPropertyString("scheme"));
        assertEquals("/subdriver/api", info.getPropertyString("api"));
        assertEquals("/healthz", info.getPropertyString("health"));
        assertEquals("/riff/v1", info.getPropertyString("riff"));
        assertEquals("/admin", info.getPropertyString("admin"));
    }
}
