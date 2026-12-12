package usdot.v2x.app.api.repositories.broker;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.broker.MqttBrokerRetainedPolicy;

@Repository
public interface MqttBrokerRetainedPolicyRepository extends JpaRepository<MqttBrokerRetainedPolicy, Long> {

    Optional<MqttBrokerRetainedPolicy> findByTopicFilter(String topicFilter);

    List<MqttBrokerRetainedPolicy> findAllByOrderByTopicFilterAsc();
}
