package limitium.art.camunda.backend.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The instance's {@link Role}, bound and checked once; everything else is given the bean. */
@Configuration
public class RoleConfiguration {

    @Bean
    public Role role(@Value("${dmn.role:author}") String value) {
        return Role.parse(value);
    }
}
