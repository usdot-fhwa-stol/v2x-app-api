package usdot.v2x.app.api.repositories.broker;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.broker.MqttBrokerDeniedSubject;

@Repository
public interface MqttBrokerDeniedSubjectRepository extends JpaRepository<MqttBrokerDeniedSubject, Long> {

    Optional<MqttBrokerDeniedSubject> findBySubject(String subject);

    List<MqttBrokerDeniedSubject> findAllByOrderBySubjectAsc();
}
