package dev.applcontainer.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
public class WebAssets implements WebMvcConfigurer {
    final String path;

    public WebAssets() throws IOException {
        path = "/assets/" + new ClassPathResource("web-assets.version")
                .getContentAsString(StandardCharsets.US_ASCII).strip();
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // Only fingerprinted files may be reused without contacting the server.
        registry.addResourceHandler(path + "/**")
                .addResourceLocations("classpath:/static/")
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePrivate().immutable());
        registry.addResourceHandler("/favicon.ico")
                .addResourceLocations("classpath:/static/")
                .setCacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate());
    }
}
