package io.jvmscope.server;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
final class AdminApi {
    private static final String ADMIN = "jvmscope.admin";
    private final AppRegistry apps;

    AdminApi(AppRegistry apps) { this.apps = apps; }
    record Login(String password) {}
    record Create(String id) {}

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
        if (!apps.validPassword(login.password())) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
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
    AppRegistry.Credential create(@RequestHeader(value="Authorization",required=false) String auth,
                                  @RequestBody Create input) throws Exception {
        authorize(apps,auth);
        return apps.create(input.id());
    }

    @PostMapping("/apps/{app}/token/rotate")
    AppRegistry.Credential rotate(@RequestHeader(value="Authorization",required=false) String auth,
                                  @PathVariable("app") String app) throws Exception {
        authorize(apps,auth);
        return apps.rotate(app);
    }

    @DeleteMapping("/apps/{app}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@RequestHeader(value="Authorization",required=false) String auth,
                @PathVariable("app") String app) throws Exception {
        authorize(apps,auth);
        apps.delete(app);
    }
}
