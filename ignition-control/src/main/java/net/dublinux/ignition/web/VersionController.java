package net.dublinux.ignition.web;

import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Which build is running — pages poll this to notice a newer deploy and offer a refresh. */
@RestController
public class VersionController {

    private final String version;

    public VersionController(Optional<BuildProperties> build, @Value("${APP_VERSION:}") String assigned) {
        this.version = GlobalModelAdvice.runningVersion(assigned, build.map(BuildProperties::getVersion).orElse("dev"));
    }

    @GetMapping("/api/version")
    public ResponseEntity<Map<String, String>> version() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("v", version));
    }
}
