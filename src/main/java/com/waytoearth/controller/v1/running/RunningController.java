package com.waytoearth.controller.v1.running;


import com.waytoearth.dto.request.running.*;
import com.waytoearth.dto.response.common.ApiResponse;
import com.waytoearth.dto.response.common.CursorPageResponse;
import com.waytoearth.dto.response.common.PagedResponse;
import com.waytoearth.dto.response.running.*;
import com.waytoearth.security.AuthUser;
import com.waytoearth.security.AuthenticatedUser;
import com.waytoearth.service.running.RunningService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Tag(name = "러닝 기록 API", description = "러닝 시작, 업데이트, 완료 및 기록 조회 관련 API")
@RestController
@RequestMapping("/v1/running")
@RequiredArgsConstructor
public class RunningController {

    private final RunningService runningService;
    private final com.waytoearth.service.running.route.RouteBlobPreparer routeBlobPreparer;

    @Operation(summary = "러닝 시작")
    @PostMapping("/start")
    public ResponseEntity<ApiResponse<RunningStartResponse>> start(
            @AuthUser AuthenticatedUser user,
            @RequestBody RunningStartRequest request) {
        RunningStartResponse response = runningService.startRunning(user, request);
        return ResponseEntity.ok(ApiResponse.success(response, "러닝이 성공적으로 시작되었습니다."));
    }

    @Operation(summary = "러닝 중 주기 업데이트")
    @PostMapping("/update")
    public ResponseEntity<ApiResponse<RunningUpdateResponse>> update(
            @AuthUser AuthenticatedUser user,
            @RequestBody RunningUpdateRequest request) {
        runningService.updateRunning(user, request);
        RunningUpdateResponse response = new RunningUpdateResponse(true);
        return ResponseEntity.ok(ApiResponse.success(response, "러닝 데이터가 성공적으로 업데이트되었습니다."));
    }

    @Operation(summary = "러닝 일시정지")
    @PostMapping("/pause")
    public ResponseEntity<ApiResponse<RunningPauseResumeResponse>> pause(
            @AuthUser AuthenticatedUser user,
            @RequestBody RunningPauseResumeRequest request) {
        runningService.pauseRunning(user, request);
        RunningPauseResumeResponse response = new RunningPauseResumeResponse(true, "PAUSED");
        return ResponseEntity.ok(ApiResponse.success(response, "러닝이 일시정지되었습니다."));
    }

    @Operation(summary = "러닝 재개")
    @PostMapping("/resume")
    public ResponseEntity<ApiResponse<RunningPauseResumeResponse>> resume(
            @AuthUser AuthenticatedUser user,
            @RequestBody RunningPauseResumeRequest request) {
        runningService.resumeRunning(user, request);
        RunningPauseResumeResponse response = new RunningPauseResumeResponse(true, "RUNNING");
        return ResponseEntity.ok(ApiResponse.success(response, "러닝이 재개되었습니다."));
    }

    @Operation(summary = "러닝 완료")
    @PostMapping("/complete")
    public ResponseEntity<ApiResponse<RunningCompleteResponse>> complete(
            @AuthUser AuthenticatedUser user,
            @RequestBody RunningCompleteRequest request) {
        // 경로 인코딩은 트랜잭션 밖(여기)에서 — 인코딩 시간이 DB 커넥션 점유에 안 들어가게 (07 §8-1).
        // 실패해도 예외를 던지지 않고 blob만 건너뛴다.
        var preparedRoute = routeBlobPreparer.prepare(request);
        RunningCompleteResponse response = runningService.completeRunning(user, request, preparedRoute);
        return ResponseEntity.ok(ApiResponse.success(response, "러닝이 성공적으로 완료되었습니다."));
    }

    @Operation(summary = "러닝 제목 수정")
    @PatchMapping("/{recordId}/title")
    public ResponseEntity<ApiResponse<Void>> updateTitle(
            @AuthUser AuthenticatedUser user,
            @PathVariable Long recordId,
            @RequestBody RunningTitleUpdateRequest request) {
        runningService.updateTitle(user, recordId, request);
        return ResponseEntity.ok(ApiResponse.success("러닝 제목이 성공적으로 수정되었습니다."));
    }

    @Operation(summary = "러닝 상세 조회(경로 포함)")
    @GetMapping("/{recordId}")
    public ResponseEntity<ApiResponse<RunningCompleteResponse>> detail(
            @AuthUser AuthenticatedUser user,
            @PathVariable Long recordId) {
        RunningCompleteResponse response = runningService.getDetail(user, recordId);
        return ResponseEntity.ok(ApiResponse.success(response, "러닝 상세 정보를 성공적으로 조회했습니다."));
    }

    @Operation(summary = "러닝 기록 목록 조회 (Offset 페이징)")
    @GetMapping("/records")
    public ResponseEntity<ApiResponse<PagedResponse<RunningRecordSummaryResponse>>> getRecords(
            @AuthUser AuthenticatedUser user,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size
    ) {
        Pageable pageable = PageRequest.of(page, size);
        Page<RunningRecordSummaryResponse> pageResult = runningService.getRecords(user, pageable);

        PagedResponse<RunningRecordSummaryResponse> pagedData = PagedResponse.of(pageResult);
        return ResponseEntity.ok(ApiResponse.success(pagedData, "러닝 기록 목록을 성공적으로 조회했습니다."));
    }

    @Operation(
        summary = "러닝 기록 목록 조회 (Cursor 페이징)",
        description = """
            커서 기반 무한 스크롤용 API

            **첫 페이지 조회:**
            GET /v1/running/records/cursor?size=10

            **다음 페이지 조회:**
            GET /v1/running/records/cursor?cursor=91&size=10

            **응답 예시:**
            {
              "content": [...],
              "nextCursor": 81,
              "hasNext": true,
              "size": 10
            }
            """
    )
    @GetMapping("/records/cursor")
    public ResponseEntity<ApiResponse<CursorPageResponse<RunningRecordSummaryResponse>>> getRecordsByCursor(
            @AuthUser AuthenticatedUser user,
            @Parameter(description = "마지막으로 본 기록의 ID (없으면 첫 페이지)", example = "91")
            @RequestParam(required = false) Long cursor,
            @Parameter(description = "한 번에 가져올 데이터 개수", example = "10")
            @RequestParam(defaultValue = "10") int size
    ) {
        CursorPageResponse<RunningRecordSummaryResponse> response =
                runningService.getRecordsByCursor(user, cursor, size);

        return ResponseEntity.ok(ApiResponse.success(response, "러닝 기록 목록을 성공적으로 조회했습니다."));
    }

}

