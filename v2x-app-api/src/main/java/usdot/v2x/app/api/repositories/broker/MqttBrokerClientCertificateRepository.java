package usdot.v2x.app.api.repositories.broker;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.broker.MqttBrokerClientCertificate;

@Repository
public interface MqttBrokerClientCertificateRepository extends JpaRepository<MqttBrokerClientCertificate, Long> {

    List<MqttBrokerClientCertificate> findAllByUserIdOrderByCreatedAtAscIdAsc(Long userId);

    Optional<MqttBrokerClientCertificate> findByFingerprintSha256(String fingerprintSha256);

    long countByUserId(Long userId);

    void deleteAllByUserId(Long userId);
}
