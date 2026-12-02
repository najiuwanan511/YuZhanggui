package com.yuzhanggui.captcha;

import com.microsoft.playwright.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.nio.file.*;
import java.util.*;
import static com.yuzhanggui.captcha.CaptchaEvidenceStore.*;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in, real headless browser; local HTML only, no platform accounts or network. */
@EnabledIfSystemProperty(named = "captcha.browser.tests", matches = "true")
class CaptchaComponentObserverBrowserTest {
    @TempDir Path directory;
    static Playwright playwright;
    static Browser browser;
    BrowserContext context;
    Page page;
    CaptchaEvidenceStore store;
    final CaptchaComponentObserver observer = new CaptchaComponentObserver();
    static final String TRACK = "<div class='nc_scale' style='width:300px;height:40px;background:#ddd'>Slide</div>";

    @BeforeAll static void startBrowser() {
        playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true);
        String override = System.getProperty("captcha.browser.executable");
        if (override != null) options.setExecutablePath(Path.of(override));
        else for (String path : List.of("C:/Program Files/Google/Chrome/Application/chrome.exe",
                "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe")) {
            if (Files.isRegularFile(Path.of(path))) { options.setExecutablePath(Path.of(path)); break; }
        }
        browser = playwright.chromium().launch(options);
    }
    @AfterAll static void stopBrowser() {
        if (browser != null) browser.close();
        if (playwright != null) playwright.close();
    }
    @BeforeEach void setup() {
        context = browser.newContext(new Browser.NewContextOptions().setViewportSize(1600, 900).setDeviceScaleFactor(1));
        // A test must never navigate to the live platform.
        context.route("**/*", route -> route.abort());
        page = context.newPage();
        store = new CaptchaEvidenceStore(directory.toString(), true, 100);
    }
    @AfterEach void closeContext() { context.close(); }

    @Test void savesOnlyTrackNotLoginPage() throws Exception {
        page.setContent("<h1>PRIVATE_ACCOUNT_FIXTURE</h1><input value='PRIVATE_PASSWORD_FIXTURE'>"
                + "<div style='position:absolute;left:0;top:160px'>" + TRACK + "</div>");
        String id = UUID.randomUUID().toString();
        Observation observation = observer.observe(page, store, id, 750);
        assertEquals(CaptureStatus.CAPTURED, observation.status());
        assertEquals(ComponentType.NC_TRACK, observation.component());
        var image = ImageIO.read(directory.resolve(id + ".png").toFile());
        assertEquals(300, image.getWidth()); assertEquals(40, image.getHeight());
        System.out.println("LOCAL_CAPTURE component=NC_TRACK image=300x40 fullPage=false");
    }

    @Test void capturesKnownComponentInsideIframe() throws Exception {
        page.setContent("<p>PRIVATE_ACCOUNT_FIXTURE</p><iframe style='margin:80px;width:450px;height:180px'></iframe>");
        page.frames().get(1).setContent(TRACK);
        String id = UUID.randomUUID().toString();
        Observation observation = observer.observe(page, store, id, 750);
        assertEquals(CaptureStatus.CAPTURED, observation.status());
        assertEquals(2, observation.frameCount());
        assertEquals(300, ImageIO.read(directory.resolve(id + ".png").toFile()).getWidth());
    }

    @Test void unknownComponentStoresNoPageScreenshot() throws Exception {
        page.setContent("<input value='PRIVATE_PASSWORD_FIXTURE'><canvas width='300' height='100'></canvas>");
        Observation observation = observer.observe(page, store, UUID.randomUUID().toString(), 750);
        assertEquals(CaptureStatus.NOT_FOUND, observation.status());
        assertNull(observation.imageFile());
        try (var files = Files.list(directory)) { assertEquals(0, files.count()); }
    }

    @Test void oversizedOrFormContainingRegionIsNotCaptured() {
        page.setContent("<div class='nc_scale' style='width:1300px;height:40px'>Fixture</div>");
        assertEquals(CaptureStatus.TOO_LARGE, observer.observe(page, store, UUID.randomUUID().toString(), 750).status());
        page.setContent("<div class='nc_scale' style='width:300px;height:40px'><input value='PRIVATE'></div>");
        assertEquals(CaptureStatus.NOT_FOUND, observer.observe(page, store, UUID.randomUUID().toString(), 750).status());
    }

    @Test void laterAppearingComponentIsCapturedOnceAndSurvivesRestart() {
        var diagnostics = new CaptchaAttemptDiagnostics();
        ReflectionTestUtils.setField(diagnostics, "evidenceStore", store);
        ReflectionTestUtils.setField(diagnostics, "componentObserver", observer);
        try (var attempt = diagnostics.start(7L)) {
            page.setContent("<p>Loading fixture</p>");
            assertFalse(attempt.observe(page, 750));
            page.setContent(TRACK);
            assertTrue(attempt.observe(page, 750));
            assertTrue(attempt.observe(page, 750));
            attempt.result(CaptchaAttemptDiagnostics.Outcome.HEADLESS_WITHOUT_REMOTE);
        }
        var record = new CaptchaEvidenceStore(directory.toString(), true, 100).history().records().getFirst();
        assertEquals(2, record.observationAttempts());
        assertEquals(CaptureStatus.CAPTURED, record.observation().status());
        assertTrue(Files.isRegularFile(directory.resolve(record.observation().imageFile())));
        System.out.println("LOCAL_RESTART records=1 observationAttempts=2 capture=CAPTURED outcome=HEADLESS_WITHOUT_REMOTE");
    }
}
