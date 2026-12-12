package com.vijay.mall.common.web;

import com.vijay.mall.common.AppProps;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.context.annotation.Configuration;
import org.springframework.format.FormatterRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * In dev the app serves /img itself (cached for a year: every upload has a fresh UUID name, so a file never changes); in production nginx serves the same folder. Also makes every {@code Instant} query parameter
 * accept the same forms as a JSON body field (see {@link RequestInstants}).
 * <p>When {@code app.web-dir} (WEB_DIR) names a folder, the built Flutter web app in it is served on the same port as the API (the
 * Windows installer uses this, so a till needs no separate web server and no CORS). Blank (the default) serves no app.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {
  private final AppProps props;
  private final String webDir;

  /** Creates the configuration. */
  public WebConfig(AppProps props, @Value("${app.web-dir:}") String webDir) {
    this.props = props;
    this.webDir = webDir == null ? "" : webDir.trim();
  }

  /** Opens the web app's index.html on the bare address. */
  @Override
  public void addViewControllers(ViewControllerRegistry registry) {
    if (!webDir.isEmpty()) registry.addViewController("/").setViewName("forward:/index.html");
  }

  /** Reads an {@code Instant} request parameter with {@link RequestInstants#parse}. */
  @Override
  public void addFormatters(FormatterRegistry registry) {
    registry.addConverter(String.class, Instant.class, RequestInstants::parse);
  }

  @Override
  public void addResourceHandlers(ResourceHandlerRegistry registry) {
    String dir = Path.of(props.imagesDir()).toAbsolutePath().toUri().toString();
    registry.addResourceHandler("/img/**").addResourceLocations(dir)
        .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
    if (!webDir.isEmpty()) {
      // The app's files keep their names on every build (main.dart.js ...): the browser must check for a new copy on each load.
      registry.addResourceHandler("/**").addResourceLocations(Path.of(webDir).toAbsolutePath().toUri().toString())
          .setCacheControl(CacheControl.noCache());
    }
  }
}
