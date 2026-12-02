package com.yuzhanggui.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApplicationYamlConfigurationTest {
    @Test
    void applicationYamlParsesAndEvidenceSettingsAreSiblingsOfBrowserSettings() throws Exception {
        var sources = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"));
        var properties = sources.getFirst();
        assertEquals("${CAPTCHA_EVIDENCE_ENABLED:true}", properties.getProperty("app.captcha.evidence-enabled"));
        assertEquals("${CAPTCHA_EVIDENCE_DIR:./data/captcha-evidence}", properties.getProperty("app.captcha.evidence-dir"));
        assertEquals("${CAPTCHA_EVIDENCE_MAX_RECORDS:100}", properties.getProperty("app.captcha.evidence-max-records"));
        assertEquals("${CAPTCHA_BROWSER_ENABLED:true}", properties.getProperty("app.captcha.enabled"));
    }
}
