package com.waytoearth.repository.running;

import com.waytoearth.entity.running.RunningRouteBlob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface RunningRouteBlobRepository extends JpaRepository<RunningRouteBlob, Long> {

    /**
     * 경로 바이트만 PK로 읽는다. 조회 경로에 필요한 건 바이트뿐이라 엔티티(관리 상태 등록·RunningRecord 프록시)를
     * 만들 이유가 없다. 쓰기 트랜잭션 안에서 엔티티로 읽으면 더티 체킹용 스냅샷으로 byte[]가 한 벌 더 생긴다
     * (readOnly 트랜잭션은 스냅샷 생략) → 호출 위치와 무관하게 안전한 프로젝션으로(07 B5).
     */
    @Query("select b.data from RunningRouteBlob b where b.runningRecordId = :recordId")
    Optional<byte[]> findDataByRunningRecordId(@Param("recordId") Long recordId);
}
