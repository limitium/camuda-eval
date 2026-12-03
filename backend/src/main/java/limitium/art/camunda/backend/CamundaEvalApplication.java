package limitium.art.camunda.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@SpringBootApplication
public class CamundaEvalApplication {

    public static void main(String[] args) {
        SpringApplication.run(CamundaEvalApplication.class, args);
    }

    /** Shut down with the context (Spring infers {@code shutdown}), letting started runs finish. */
    @Bean
    public ExecutorService executorService() {
        // Test runs are CPU work: at most one per core at a time, the rest wait their turn, so a burst
        // of runs cannot exhaust the server's threads.
        int workers = Math.max(2, Runtime.getRuntime().availableProcessors());
        return new ThreadPoolExecutor(workers, workers, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(500), new ThreadPoolExecutor.AbortPolicy());
    }
}
