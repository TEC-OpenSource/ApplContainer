package dev.applcontainer.authentication;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class EaiRequestTest {
    @Test
    void usesConnectionAddressOrZeroWhenUnavailable() {
        var auth = UsernamePasswordAuthenticationToken.unauthenticated("user", "");
        assertEquals("0.0.0.0", EaiAuthentication.clientIp(auth));
        var request = new MockHttpServletRequest();
        request.addHeader("X-Forwarded-For", "192.0.2.99");
        for (String address : new String[]{null, " ", "192.0.2.1", "2001:db8::1"}) {
            request.setRemoteAddr(address);
            auth.setDetails(new WebAuthenticationDetails(request));
            assertEquals(address == null || address.isBlank() ? "0.0.0.0" : address, EaiAuthentication.clientIp(auth));
        }
    }

    @Test
    void loginAndLogoutUseSixtySecondTimeout() {
        var config = new EaiSettings.Config(1,true,"https://example.test","system","login","logout");
        config.validate();
        var client = new EaiClient(new ObjectMapper());
        for (String password : new String[]{"test", null}) {
            var request = client.request(config,"user","192.0.2.1",password);
            assertEquals(Duration.ofSeconds(60), request.timeout().orElseThrow());
            assertEquals("192.0.2.1", request.headers().firstValue("X-Forwarded-For").orElseThrow());
        }
    }
}
