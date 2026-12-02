package com.yuzhanggui.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.microsoft.playwright.BrowserContext;
import com.yuzhanggui.config.PlaywrightManager;
import com.yuzhanggui.entity.XianyuCookie;
import com.yuzhanggui.mapper.XianyuCookieMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Executes the real LambdaUpdateWrapper SQL/parameters against an isolated H2 database. */
@SuppressWarnings({"unchecked", "rawtypes"})
class CaptchaCredentialPersistenceSqlTest {
    private static final Pattern PARAMETER = Pattern.compile("#\\{ew\\.paramNameValuePairs\\.(\\w+)}");

    @Test
    void onlyTheExpectedRowChangesAndOldTokensAreInvalidated() throws Exception {
        try (var db = database()) {
            var fixture = fixture(db);
            assertTrue(fixture.service.persistCaptchaCookies(7L, fixture.original,
                    Map.of("unb", "fixture", "x5sec", "captured"), fixture.context));
            try (var rows = db.createStatement().executeQuery("SELECT * FROM xianyu_cookie ORDER BY id")) {
                assertTrue(rows.next());
                assertTrue(rows.getString("cookie_text").contains("x5sec=captured"));
                assertEquals(2, rows.getInt("cookie_status"));
                assertNull(rows.getString("websocket_token"));
                assertNull(rows.getObject("token_expire_time"));
                assertTrue(rows.next());
                assertEquals("other-account", rows.getString("cookie_text"));
                assertEquals("other-token", rows.getString("websocket_token"));
                assertTrue(rows.next());
                assertEquals("historical-row", rows.getString("cookie_text"));
                assertFalse(rows.next());
            }
            verify(fixture.manager).saveContext(7L, fixture.context);
        }
    }

    @Test
    void databaseCompareAndSetRejectsACookieChangedAfterTheRead() throws Exception {
        try (var db = database()) {
            var fixture = fixture(db);
            db.createStatement().executeUpdate("UPDATE xianyu_cookie SET cookie_text='new-login' WHERE id=1");
            // Mapper read deliberately returns the old snapshot, simulating a concurrent write.
            assertFalse(fixture.service.persistCaptchaCookies(7L, fixture.original,
                    Map.of("x5sec", "captured"), fixture.context));
            try (var rows = db.createStatement().executeQuery("SELECT cookie_text FROM xianyu_cookie WHERE id=1")) {
                assertTrue(rows.next());
                assertEquals("new-login", rows.getString(1));
            }
            verifyNoInteractions(fixture.manager);
        }
    }

    @Test
    void deletedCredentialRowCannotReportSuccess() throws Exception {
        try (var db = database()) {
            var fixture = fixture(db);
            db.createStatement().executeUpdate("DELETE FROM xianyu_cookie WHERE id=1");
            assertFalse(fixture.service.persistCaptchaCookies(7L, fixture.original,
                    Map.of("x5sec", "captured"), fixture.context));
            verifyNoInteractions(fixture.manager);
        }
    }

    private record Fixture(CookieRefreshServiceImpl service, XianyuCookie original,
                           PlaywrightManager manager, BrowserContext context) {}

    private Fixture fixture(Connection db) throws Exception {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), XianyuCookie.class);
        var service = new CookieRefreshServiceImpl();
        var mapper = mock(XianyuCookieMapper.class);
        var manager = mock(PlaywrightManager.class);
        var context = mock(BrowserContext.class);
        var original = new XianyuCookie();
        original.setId(1L);
        original.setXianyuAccountId(7L);
        original.setCookieText("unb=fixture; x5sec=old");
        ReflectionTestUtils.setField(service, "cookieMapper", mapper);
        ReflectionTestUtils.setField(service, "playwrightManager", manager);
        ReflectionTestUtils.setField(service, "credentialUpdateCoordinator", new CredentialUpdateCoordinator());
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(original);
        when(mapper.update(isNull(), any(Wrapper.class))).thenAnswer(call -> execute(db, call.getArgument(1)));
        return new Fixture(service, original, manager, context);
    }

    private int execute(Connection db, LambdaUpdateWrapper<XianyuCookie> wrapper) throws Exception {
        String sql = "UPDATE xianyu_cookie SET " + wrapper.getSqlSet() + " WHERE " + wrapper.getSqlSegment();
        var parameters = new ArrayList<Object>();
        var matcher = PARAMETER.matcher(sql);
        StringBuilder boundSql = new StringBuilder();
        while (matcher.find()) {
            parameters.add(wrapper.getParamNameValuePairs().get(matcher.group(1)));
            matcher.appendReplacement(boundSql, "?");
        }
        matcher.appendTail(boundSql);
        try (var statement = db.prepareStatement(boundSql.toString())) {
            for (int i = 0; i < parameters.size(); i++) statement.setObject(i + 1, parameters.get(i));
            return statement.executeUpdate();
        }
    }

    private Connection database() throws Exception {
        var db = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        db.createStatement().execute("""
                CREATE TABLE xianyu_cookie (id BIGINT PRIMARY KEY, xianyu_account_id BIGINT,
                    cookie_text VARCHAR(2048), cookie_status INT, m_h5_tk VARCHAR(256),
                    websocket_token VARCHAR(256), token_expire_time BIGINT)
                """);
        db.createStatement().execute("""
                INSERT INTO xianyu_cookie VALUES
                (1,7,'unb=fixture; x5sec=old',2,'fixture','old-token',123),
                (2,8,'other-account',1,'other','other-token',456),
                (3,7,'historical-row',2,'historical','historical-token',789)
                """);
        return db;
    }
}
