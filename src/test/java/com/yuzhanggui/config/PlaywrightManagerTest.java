package com.yuzhanggui.config;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PlaywrightManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void desktopBrowserFallbackNamesAreExplicit() {
        assertEquals("Playwright Chromium", PlaywrightManager.browserChannelName(null));
        assertEquals("系统 chrome", PlaywrightManager.browserChannelName("chrome"));
        assertEquals("系统 msedge", PlaywrightManager.browserChannelName("msedge"));
    }

    @Test
    void fallsBackToSystemChromeWhenBundledChromiumIsMissing() {
        PlaywrightManager manager = new PlaywrightManager();
        Playwright playwright = mock(Playwright.class);
        BrowserType browserType = mock(BrowserType.class);
        Browser browser = mock(Browser.class);
        List<BrowserType.LaunchOptions> attempts = new ArrayList<>();

        when(playwright.chromium()).thenReturn(browserType);
        when(browserType.launch(any(BrowserType.LaunchOptions.class))).thenAnswer(invocation -> {
            BrowserType.LaunchOptions options = invocation.getArgument(0);
            attempts.add(options);
            if (options.channel == null) {
                throw new RuntimeException("bundled browser missing");
            }
            return browser;
        });
        ReflectionTestUtils.setField(manager, "playwright", playwright);
        ReflectionTestUtils.setField(manager, "browserHeadless", false);

        Browser launched = ReflectionTestUtils.invokeMethod(manager, "launchAvailableBrowser");

        assertSame(browser, launched);
        assertEquals(2, attempts.size());
        assertEquals(null, attempts.get(0).channel);
        assertEquals("chrome", attempts.get(1).channel);
        assertEquals(false, attempts.get(1).headless);
        assertEquals(15_000D, attempts.get(1).timeout);
    }

    @Test
    void keepsStableIsolatedBrowserStatePathPerAccount() throws Exception {
        PlaywrightManager manager = new PlaywrightManager();
        ReflectionTestUtils.setField(manager, "browserProfileDir", tempDir.toString());

        Path first = manager.profilePath(7L);
        Path sameAccount = manager.profilePath(7L);
        Path anotherAccount = manager.profilePath(8L);

        assertEquals(first, sameAccount);
        assertEquals("account-7.json", first.getFileName().toString());
        org.junit.jupiter.api.Assertions.assertNotEquals(first, anotherAccount);
    }

    @Test
    void closesBothProcessesOnlyAfterLastContextHasBeenIdle() {
        PlaywrightManager manager = new PlaywrightManager();
        Browser browser = mock(Browser.class);
        Playwright driver = mock(Playwright.class);
        ReflectionTestUtils.setField(manager, "browserProfileDir", tempDir.toString());
        ReflectionTestUtils.setField(manager, "browser", browser);
        ReflectionTestUtils.setField(manager, "playwright", driver);
        ReflectionTestUtils.setField(manager, "initialized", true);
        when(browser.isConnected()).thenReturn(true);
        BrowserContext a = mock(BrowserContext.class);
        BrowserContext b = mock(BrowserContext.class);
        List<Consumer<BrowserContext>> close = new ArrayList<>();
        for (var context : List.of(a, b)) {
            doAnswer(call -> { close.add(call.getArgument(0)); return null; }).when(context).onClose(any());
        }
        when(browser.newContext(any())).thenReturn(a, b);
        manager.createContext(1L);
        manager.createContext(2L);
        close.get(0).accept(a);
        expireIdleClock(manager);
        manager.releaseIdleBrowser();
        verify(browser, never()).close();
        close.get(1).accept(b);
        manager.releaseIdleBrowser();
        verify(browser, never()).close();

        expireIdleClock(manager);
        ReflectionTestUtils.setField(manager, "browserIdleSeconds", 0L);
        manager.releaseIdleBrowser();
        verify(driver, never()).close();
        ReflectionTestUtils.setField(manager, "browserIdleSeconds", 300L);
        manager.releaseIdleBrowser();
        manager.releaseIdleBrowser();
        verify(browser).close();
        verify(driver).close();
        assertFalse(manager.isInitialized());
    }

    @Test
    void failureOpeningAnotherPageDoesNotKillAnActiveContext() {
        PlaywrightManager manager = new PlaywrightManager();
        Browser browser = mock(Browser.class);
        ReflectionTestUtils.setField(manager, "browser", browser);
        when(browser.isConnected()).thenReturn(true);
        when(browser.newContext(any())).thenReturn(mock(BrowserContext.class))
                .thenThrow(new RuntimeException("second page unavailable"));
        manager.createContext();
        assertThrows(IllegalStateException.class, manager::createContext);
        expireIdleClock(manager);
        manager.releaseIdleBrowser();
        verify(browser, never()).close();
    }

    private static void expireIdleClock(PlaywrightManager manager) {
        ReflectionTestUtils.setField(manager, "idleSinceNanos", System.nanoTime() - TimeUnit.MINUTES.toNanos(6));
    }
}
