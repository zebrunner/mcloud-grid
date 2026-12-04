package com.zebrunner.mcloud.grid.servlets;

import com.zebrunner.mcloud.grid.NodeRegistrations;
import org.testng.Assert;
import org.testng.annotations.Test;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The transport of a registration stf-proxy tells (X-MCloud-Node-Transport): a plain registration is refused without
 * NODE_LEGACY_REGISTRATION, warned about with it.
 */
public class NodeRegistrationTest {

    private static HttpServletRequest request(Map<String, String> headers, String body) {
        ByteArrayInputStream input = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        ServletInputStream stream = new ServletInputStream() {
            @Override
            public int read() {
                return input.read();
            }

            @Override
            public boolean isFinished() {
                return input.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {
                throw new UnsupportedOperationException();
            }
        };
        return ServletStubs.stub(HttpServletRequest.class, (method, args) -> {
            if ("getHeader".equals(method)) {
                return headers.get((String) args[0]);
            }
            if ("getInputStream".equals(method)) {
                return stream;
            }
            return null;
        });
    }

    @Test
    public void aPlainRegistrationIsRefusedWithoutLegacyRegistration() throws Exception {
        NodeRegistration servlet = new NodeRegistration(null, new NodeRegistrations(), false);
        List<Object> errors = new ArrayList<>();
        HttpServletResponse response = ServletStubs.stub(HttpServletResponse.class, (method, args) -> {
            if ("sendError".equals(method)) {
                errors.add(args[0]);
                errors.add(args[1]);
            }
            if ("setHeader".equals(method)) {
                Assert.fail("no header for a refused registration: " + args[0]);
            }
            return null;
        });

        servlet.doPost(request(Map.of(NodeRegistration.TRANSPORT_HEADER, " Plain "), "{\"configuration\": {}}"), response);

        Assert.assertEquals(errors.get(0), HttpServletResponse.SC_FORBIDDEN);
        Assert.assertTrue(String.valueOf(errors.get(1)).startsWith("The hub takes the registrations of the nodes over TLS or the WireGuard "
                + "tunnel of MCloud only (NODE_LEGACY_REGISTRATION=false of the hub)"), String.valueOf(errors.get(1)));
    }

    @Test
    public void aPlainRegistrationIsWarnedAboutOnceInAWhile() {
        NodeRegistration servlet = new NodeRegistration(null, new NodeRegistrations(), true);
        Instant at = Instant.parse("2026-11-09T12:00:00Z");

        Assert.assertTrue(servlet.warnAboutPlainRegistration("192.0.2.10", at));
        Assert.assertFalse(servlet.warnAboutPlainRegistration("192.0.2.11", at.plusSeconds(599)));
        Assert.assertTrue(servlet.warnAboutPlainRegistration(null, at.plusSeconds(600)));
    }
}
