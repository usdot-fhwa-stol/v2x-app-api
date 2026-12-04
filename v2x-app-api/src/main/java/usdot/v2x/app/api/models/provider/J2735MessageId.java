package usdot.v2x.app.api.models.provider;

import org.hibernate.annotations.Immutable;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

/**
 * A J2735 message type and its DSRCmsgID, from the read-only
 * {@code j2735_message_ids} reference table seeded by migration 010.
 */
@Entity
@Immutable
@Table(name = "j2735_message_ids")
@Data
public class J2735MessageId {

    /** Short code, e.g. {@code MAP}. */
    @Id
    @Column(name = "code", nullable = false, length = 16)
    private String code;

    /** DSRCmsgID, e.g. 18 for MAP. */
    @Column(name = "message_id", nullable = false, unique = true)
    private Integer messageId;

    /** DSRCmsgID name in jpo-asn-pojos, e.g. {@code mapData}. */
    @Column(name = "asn1_name", nullable = false, unique = true, length = 64)
    private String asn1Name;

    @Column(name = "description", columnDefinition = "TEXT")
    private String description;
}
