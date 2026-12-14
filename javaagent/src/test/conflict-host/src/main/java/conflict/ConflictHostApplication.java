package conflict;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Conflict host for M8 old defect 5: a Spring Boot application whose Jackson (2.15.4) differs from the
 * one the javaagent bundles (2.17.2). It prints the Jackson it really loads ({@code HOST_JACKSON ...}),
 * serves {@code /api/ping} as JSON written by its own ObjectMapper, and holds a bean whose field is a
 * {@code JsonNode} built by that ObjectMapper - the three paths where two Jackson copies could collide.
 */
@SpringBootApplication
public class ConflictHostApplication {

    public static void main(String[] args) {
        SpringApplication.run(ConflictHostApplication.class, args);
    }

    @RestController
    static class PingController {

        private final ObjectMapper mapper;

        PingController(ObjectMapper mapper) {
            this.mapper = mapper;
        }

        @GetMapping("/api/ping")
        public ResponseEntity<String> ping() throws Exception {
            return ResponseEntity.ok(mapper.writeValueAsString(mapper.createObjectNode()
                    .put("ok", true)
                    .put("from", "host")
                    .put("jackson", ObjectMapper.class.getPackage().getImplementationVersion())));
        }
    }

    /** A bean with a JsonNode field: the agent renders it through toString(), which uses this host's Jackson. */
    static class ConflictPayload {

        final JsonNode payload;

        ConflictPayload(ObjectMapper mapper) throws Exception {
            this.payload = mapper.readTree("{\"nested\":{\"list\":[1,2,3],\"token\":\"sk-abcdef1234567890abcdef\"},\"n\":7}");
        }
    }

    @Bean(name = "conflictPayload")
    ConflictPayload conflictPayload(ObjectMapper mapper) throws Exception {
        return new ConflictPayload(mapper);
    }

    @Bean
    ApplicationRunner reportJackson(Environment env) {
        return args -> {
            String version = ObjectMapper.class.getPackage().getImplementationVersion();
            String location = ObjectMapper.class.getProtectionDomain().getCodeSource().getLocation().toString();
            System.out.println("HOST_JACKSON " + version + " " + location);
            System.out.println("HOST_PORT " + env.getProperty("local.server.port"));
            System.out.flush();
        };
    }
}
