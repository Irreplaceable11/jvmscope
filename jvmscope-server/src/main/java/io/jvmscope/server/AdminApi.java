package io.jvmscope.server;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
final class AdminApi {
    private static final String ADMIN = "jvmscope.admin";
    private final AppRegistry apps;

    private final Settings settings;

    AdminApi(AppRegistry apps, Settings settings) {
        this.apps = apps;
        this.settings = settings;
    }
    record Login(String username, String password) {}
    record Create(String id) {}
    record AgentSetup(String id, String token, int grpcPort, boolean tls) {}

    private AgentSetup setup(AppRegistry.Credential credential) {
        return new AgentSetup(credential.id(), credential.token(), settings.grpcPort(),
                !settings.hardening().grpcTlsCert().isEmpty());
    }

    @GetMapping(value="/agent/download", produces="application/zip")
    ResponseEntity<ClassPathResource> download(@RequestHeader(value="Authorization",required=false) String auth) {
        authorize(apps, auth);
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=\"jvmscope-agent.zip\"")
                .body(new ClassPathResource("downloads/jvmscope-agent.zip"));
    }

    @ModelAttribute
    void preventAdminCaching(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    static void authorize(AppRegistry apps, String bearer) {
        if (bearer != null) {
            if (apps.isAdmin(bearer)) return;
        } else if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes context) {
            var request = context.getRequest();
            var session = request.getSession(false);
            if (session != null && Boolean.TRUE.equals(session.getAttribute(ADMIN))) {
                if (!"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod())
                        && !"1".equals(request.getHeader("X-JvmScope-Request")))
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                return;
            }
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    @PostMapping(value="/login", consumes="application/json")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void login(@RequestBody Login login, HttpServletRequest request) {
        if (!apps.validLogin(login.username(), login.password())) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var previous = request.getSession(false);
        if (previous != null) previous.invalidate();
        request.getSession(true).setAttribute(ADMIN, Boolean.TRUE);
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@RequestHeader(value="Authorization",required=false) String auth, HttpServletRequest request) {
        authorize(apps,auth);
        var session = request.getSession(false);
        if (session != null) session.invalidate();
    }

    @GetMapping("/apps")
    List<AppRegistry.Summary> list(@RequestHeader(value="Authorization",required=false) String auth) throws Exception {
        authorize(apps,auth);
        return apps.list();
    }

    @PostMapping(value="/apps", consumes="application/json")
    @ResponseStatus(HttpStatus.CREATED)
    AgentSetup create(@RequestHeader(value="Authorization",required=false) String auth,
                                  @RequestBody Create input) throws Exception {
        authorize(apps,auth);
        return setup(apps.create(input.id()));
    }

    @PostMapping("/apps/{app}/token/rotate")
    AgentSetup rotate(@RequestHeader(value="Authorization",required=false) String auth,
                                  @PathVariable("app") String app) throws Exception {
        authorize(apps,auth);
        return setup(apps.rotate(app));
    }

    @GetMapping("/apps/{app}/agent-setup")
    AgentSetup agentSetup(@RequestHeader(value="Authorization",required=false) String auth,
                          @PathVariable("app") String app) throws Exception {
        authorize(apps,auth);
        return setup(apps.credential(app));
    }

    @DeleteMapping("/apps/{app}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@RequestHeader(value="Authorization",required=false) String auth,
                @PathVariable("app") String app) throws Exception {
        authorize(apps,auth);
        apps.delete(app);
    }
}
