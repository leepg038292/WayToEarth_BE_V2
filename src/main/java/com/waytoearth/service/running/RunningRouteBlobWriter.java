package com.waytoearth.service.running;

import com.waytoearth.entity.running.RunningRecord;
import com.waytoearth.entity.running.RunningRouteBlob;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * running_route_blob 1행 INSERT (07 §8-2 결정: {@code EntityManager.persist}).
 *
 * <p>{@code @MapsId} 엔티티는 id가 채워져 있어 {@code JpaRepository.save()}가 merge로 가고, merge는 INSERT 전에
 * SELECT 1회를 더 한다 → 완료마다 트랜잭션 안 DB 왕복 +1. persist는 바로 INSERT 예약만 한다.
 *
 * <p>MANDATORY: 완료 트랜잭션 안에서만 부른다(07 §8-1 — 기록과 blob이 같이 커밋되거나 같이 롤백). 밖에서 부르면 예외.
 * 중복 키는 완료 가드(E1, 행 잠금 + isCompleted) 뒤라 정상 경로에선 생기지 않는다.
 */
@Component
public class RunningRouteBlobWriter {

    @PersistenceContext
    private EntityManager entityManager;

    @Transactional(propagation = Propagation.MANDATORY)
    public void write(RunningRecord record, byte[] encoded) {
        entityManager.persist(RunningRouteBlob.of(record, encoded));
    }
}
