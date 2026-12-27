package tech.wenisch.napoli;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

/**
 * Napoli has no user accounts of its own: every sign-in is a cluster credential, so Spring's
 * default in-memory user is excluded.
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class NapoliApplication {

    public static void main(String[] args) {
        // Never let the Kubernetes client pick up a kubeconfig or service account from the host:
        // every connection must use the credentials of the person who signed in.
        System.setProperty("kubernetes.disable.autoConfigure", "true");
        SpringApplication.run(NapoliApplication.class, args);
    }
}
