package com.waytoearth.ops;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** /v1/admin/** 는 SecurityConfig에서 ADMIN만 허용한다. */
@RestController
@RequestMapping("/v1/admin/ops/incidents")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Admin Ops Incident API", description = "장애 영향 건 조회, 재처리, 확인")
public class OpsIncidentController {

    private final OpsIncidentService service;

    @Operation(summary = "영향 건 조회")
    @GetMapping("/affected")
    public OpsResponses.Affected affected(@RequestParam(required = false) String type,
                                          @RequestParam(required = false) String from,
                                          @RequestParam(required = false) String to) {
        return service.affected(type, from, to);
    }

    @Operation(summary = "재처리 (dryRun=true면 대상만 반환)")
    @PostMapping("/recover")
    public OpsResponses.Recover recover(@RequestBody OpsRecoverRequest request) {
        return service.recover(request);
    }

    @Operation(summary = "재처리 결과 확인")
    @GetMapping("/verify")
    public OpsResponses.Verify verify(@RequestParam(required = false) String type,
                                      @RequestParam(required = false) String from,
                                      @RequestParam(required = false) String to) {
        return service.verify(type, from, to);
    }
}
