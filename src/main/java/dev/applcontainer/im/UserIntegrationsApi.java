package dev.applcontainer.im;

import dev.applcontainer.authentication.EaiSettings;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/users/integrations")
public class UserIntegrationsApi {
    public record Run(ImSource.Mode mode, String target) {}
    private final EaiSettings eai;
    private final ImSync im;

    public UserIntegrationsApi(EaiSettings eai, ImSync im) {
        this.eai = eai;
        this.im = im;
    }

    @GetMapping("/eai")
    EaiSettings.Config eai() { return eai.view(); }

    @PutMapping("/eai")
    void saveEai(@RequestBody EaiSettings.Config settings) { eai.save(settings); }

    @GetMapping("/im")
    ImSync.View im() { return im.view(); }

    @GetMapping("/im/attribute-keys")
    java.util.Set<String> mappedAttributes() { return im.mappedAttributes(); }

    @PutMapping("/im")
    void saveIm(@RequestBody ImSync.Edit settings) { im.save(settings); }

    @PutMapping("/im/connection")
    ImSync.View saveConnection(@RequestBody ImSync.ConnectionEdit edit) { return im.saveConnection(edit); }

    @PutMapping("/im/query")
    ImSync.View saveQuery(@RequestBody ImSync.QueryEdit edit) { return im.saveQuery(edit); }

    @PutMapping("/im/daily")
    ImSync.View saveDaily(@RequestBody ImSync.DailyEdit edit) { return im.saveDaily(edit); }

    @PostMapping("/im/test")
    void test(@RequestBody(required = false) ImSync.Probe probe) { im.test(probe); }

    @PostMapping("/im/run")
    ImAccounts.Result run(@RequestBody Run request) { return im.manual(request.mode(),request.target()); }
}
