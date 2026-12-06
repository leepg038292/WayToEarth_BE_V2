package com.waytoearth.entity.running;

import com.waytoearth.service.running.route.RouteCodec;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapsId;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * 러닝 기록 하나의 경로 전체를 RouteCodec 형식으로 담는 1:1 테이블 (설계 06 §5.4, 구현 기록 07 §5).
 *
 * <ul>
 *   <li>PK = running_record_id. {@code @MapsId}로 FK를 겸하고 {@code @OnDelete(CASCADE)}로
 *       DDL에 ON DELETE CASCADE가 생긴다 → 기록이 지워지면 경로도 DB가 지운다(06 D17, E5 재발 방지).</li>
 *   <li>연관관계는 이쪽(blob → record) 단방향뿐. RunningRecord는 이 테이블을 모른다(06 D2) —
 *       역방향 {@code @OneToOne(mappedBy)}는 바이트코드 강화 없이는 지연 로딩이 안 돼서, 목록 조회마다
 *       blob 존재 확인 쿼리가 붙는다(07 B1).</li>
 *   <li>쓰기 후 바뀌지 않는다(완료된 경로는 불변) → updated_at 없음, setter 없음.</li>
 * </ul>
 */
@Entity
@Table(name = "running_route_blob")
@EntityListeners(AuditingEntityListener.class)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RunningRouteBlob {

    @Id
    @Column(name = "running_record_id")
    private Long runningRecordId;

    @MapsId
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "running_record_id")
    @OnDelete(action = OnDeleteAction.CASCADE)
    private RunningRecord runningRecord;

    @Column(name = "format_version", nullable = false, columnDefinition = "TINYINT")
    private Integer formatVersion;

    @Column(name = "point_count", nullable = false)
    private Integer pointCount;

    /** RouteCodec 바이트. MEDIUMBLOB(16MB) — BLOB(64KB)은 워치 4시간 55KB·12시간 165KB(07 §4)를 못 담음(06 D16). */
    @Column(name = "data", nullable = false, columnDefinition = "MEDIUMBLOB")
    private byte[] data;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    private RunningRouteBlob(RunningRecord runningRecord, byte[] data) {
        this.runningRecord = runningRecord;
        this.formatVersion = RouteCodec.FORMAT_VERSION;
        this.pointCount = RouteCodec.pointCount(data); // 헤더와 컬럼이 어긋날 수 없게 바이트에서 읽음(07 B4)
        this.data = data;
    }

    /** @param runningRecord 영속 상태이거나 getReference로 얻은 프록시(id만 있으면 됨) */
    public static RunningRouteBlob of(RunningRecord runningRecord, byte[] encoded) {
        return new RunningRouteBlob(runningRecord, encoded);
    }
}
