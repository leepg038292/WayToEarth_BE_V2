package com.waytoearth.service.running;

import com.waytoearth.dto.request.running.*;
import com.waytoearth.dto.response.common.CursorPageResponse;
import com.waytoearth.dto.response.running.RunningCompleteResponse;
import com.waytoearth.dto.response.running.RunningRecordSummaryResponse;
import com.waytoearth.dto.response.running.RunningStartResponse;
import com.waytoearth.security.AuthenticatedUser;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface RunningService {

    RunningStartResponse startRunning(AuthenticatedUser user, RunningStartRequest request);

    void updateRunning(AuthenticatedUser user, RunningUpdateRequest request);

    //  공용 DTO로 통일
    void pauseRunning(AuthenticatedUser user, RunningPauseResumeRequest request);

    void resumeRunning(AuthenticatedUser user, RunningPauseResumeRequest request);

    /** 경로 인코딩까지 이 안(트랜잭션 안)에서 한다. 점을 보내지 않는 여정 진행 경로용 — 점이 있는 완료는 아래 오버로드로. */
    RunningCompleteResponse completeRunning(AuthenticatedUser user, RunningCompleteRequest request);

    /** @param preparedRoute 트랜잭션 전에 {@code RouteBlobPreparer}로 만든 경로 blob (07 §8-1) */
    RunningCompleteResponse completeRunning(AuthenticatedUser user, RunningCompleteRequest request,
                                            com.waytoearth.service.running.route.PreparedRouteBlob preparedRoute);

    // 제목 수정
    void updateTitle(AuthenticatedUser user, Long recordId, RunningTitleUpdateRequest request);

    // 완료 페이지 재조회(경로 포함)
    RunningCompleteResponse getDetail(AuthenticatedUser user, Long recordId);

    Page<RunningRecordSummaryResponse> getRecords(AuthenticatedUser authUser, Pageable pageable);

    // 커서 기반 페이징
    CursorPageResponse<RunningRecordSummaryResponse> getRecordsByCursor(
            AuthenticatedUser user, Long cursor, int size);
}