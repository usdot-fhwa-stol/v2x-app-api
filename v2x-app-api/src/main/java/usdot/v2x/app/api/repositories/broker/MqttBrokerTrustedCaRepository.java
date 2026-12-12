package usdot.v2x.app.api.repositories.broker;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.broker.MqttBrokerTrustedCa;

@Repository
public interface MqttBrokerTrustedCaRepository extends JpaRepository<MqttBrokerTrustedCa, Long> {

    Optional<MqttBrokerTrustedCa> findByName(String name);

    Optional<MqttBrokerTrustedCa> findByFingerprintSha256(String fingerprintSha256);

    List<MqttBrokerTrustedCa> findAllByOrderByNameAsc();
}
