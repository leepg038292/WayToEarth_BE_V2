package com.waytoearth.ops;

import com.waytoearth.entity.crew.CrewStatUpdateOutbox;
import com.waytoearth.entity.crew.CrewStatUpdateOutbox.OutboxStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

/** 장애 대응 API 전용 조회·갱신. 기존 아웃박스 리포지토리는 건드리지 않는다. */
public interface OpsIncidentRepository extends Repository<CrewStatUpdateOutbox, Long> {

    @Query("SELECT o.id FROM CrewStatUpdateOutbox o " +
           "WHERE o.status = :status AND o.createdAt >= :from AND o.createdAt < :to ORDER BY o.id")
    List<Long> findIds(@Param("status") OutboxStatus status,
                       @Param("from") LocalDateTime from,
                       @Param("to") LocalDateTime to);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM CrewStatUpdateOutbox o " +
           "WHERE o.id IN :ids AND o.status = :status AND o.createdAt >= :from AND o.createdAt < :to")
    List<CrewStatUpdateOutbox> lock(@Param("ids") List<Long> ids,
                                    @Param("status") OutboxStatus status,
                                    @Param("from") LocalDateTime from,
                                    @Param("to") LocalDateTime to);

    /** 다시 PENDING으로 돌리면 기존 CrewStatOutboxSweepJob이 처리한다. */
    @Modifying
    @Query("UPDATE CrewStatUpdateOutbox o SET o.status = :pending, o.attemptCount = 0 " +
           "WHERE o.id IN :ids AND o.status = :failed")
    int requeue(@Param("ids") List<Long> ids,
                @Param("failed") OutboxStatus failed,
                @Param("pending") OutboxStatus pending);
}
