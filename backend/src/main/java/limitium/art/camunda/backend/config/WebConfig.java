package limitium.art.camunda.backend.config;

import jakarta.servlet.DispatcherType;
import limitium.art.camunda.backend.controller.IndexController;
import limitium.art.camunda.backend.git.SpaceEditInterceptor;
import limitium.art.camunda.backend.git.UserContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.util.unit.DataSize;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.function.RequestPredicates;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.List;

/**
 * The web layer's gates, in the order a request meets them: its size, who sends it, whether it came
 * from this app's own pages (a change), whether this instance makes changes at all, and the space it
 * reads or writes. No CORS mapping: the interface is served by this server (and the dev server proxies
 * {@code /api}), so no other origin is ever let in.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private static final String API = "/api/*";

    private final SpaceEditInterceptor spaceEdits;
    private final DeployOnlyGuard deployOnly;

    public WebConfig(SpaceEditInterceptor spaceEdits, DeployOnlyGuard deployOnly) {
        this.spaceEdits = spaceEdits;
        this.deployOnly = deployOnly;
    }

    @Bean
    public FilterRegistrationBean<BodyLimitFilter> bodyLimitFilter(@Value("${dmn.web.max-body-size:5MB}") DataSize max) {
        FilterRegistrationBean<BodyLimitFilter> registration = new FilterRegistrationBean<>(new BodyLimitFilter(max.toBytes()));
        registration.addUrlPatterns(API);
        registration.setOrder(0);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<IdentityFilter> identityFilter(UserContext users) {
        FilterRegistrationBean<IdentityFilter> registration = new FilterRegistrationBean<>(new IdentityFilter(users));
        registration.addUrlPatterns(API);
        registration.setOrder(1);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<RequestedByFilter> requestedByFilter() {
        FilterRegistrationBean<RequestedByFilter> registration = new FilterRegistrationBean<>(new RequestedByFilter());
        registration.addUrlPatterns(API);
        registration.setOrder(2);
        return registration;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Production changes nothing: checked before any controller.
        registry.addInterceptor(deployOnly).addPathPatterns("/api/**");
        // Every read and write of a space's files holds that space shared for the whole request.
        registry.addInterceptor(spaceEdits).addPathPatterns("/api/dmn/**", "/api/yaml/**", "/api/dmn", "/api/yaml");
    }

    /**
     * Every page of the interface is the same index; the browser's router picks the screen. Any page a
     * browser asks for — a GET for HTML, outside {@code /api} and {@code /actuator}, whose last segment
     * names no file — gets it, so a new screen needs nothing here. Files ({@code app.js}) are served as
     * files, and an unknown API path stays an honest 404. {@link IndexController} renders it, and answers
     * {@code /index.html} asked for by name.
     */
    @Bean
    public RouterFunction<ServerResponse> interfacePages(IndexController index) {
        return RouterFunctions.route(RequestPredicates.GET("/**").and(WebConfig::isPage), request -> index.html()
                .map(html -> ServerResponse.ok().contentType(MediaType.TEXT_HTML).cacheControl(CacheControl.noCache()).body(html))
                .orElseGet(() -> ServerResponse.notFound().build()));
    }

    static boolean isPage(ServerRequest request) {
        // Only what the browser asked for: an error forwarded inside the server is answered as an error.
        if (request.servletRequest().getDispatcherType() != DispatcherType.REQUEST) {
            return false;
        }
        String path = request.path();
        if (under(path, "/api") || under(path, "/actuator")) {
            return false;
        }
        if (path.substring(path.lastIndexOf('/') + 1).contains(".")) {
            return false;
        }
        List<MediaType> accepted = request.headers().accept();
        return accepted.isEmpty() || accepted.stream().anyMatch(type -> type.includes(MediaType.TEXT_HTML));
    }

    private static boolean under(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }
}
