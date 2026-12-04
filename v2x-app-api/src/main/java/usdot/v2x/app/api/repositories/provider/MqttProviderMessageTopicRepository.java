package usdot.v2x.app.api.repositories.provider;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.provider.MessageTopicDirection;
import usdot.v2x.app.api.models.provider.MqttProviderMessageTopic;

@Repository
public interface MqttProviderMessageTopicRepository extends JpaRepository<MqttProviderMessageTopic, Long> {

    List<MqttProviderMessageTopic> findAllByProviderIdOrderByDirectionAscMessageCodeAsc(Long providerId);

    Optional<MqttProviderMessageTopic> findByProviderIdAndDirectionAndMessageCode(Long providerId,
            MessageTopicDirection direction, String messageCode);
}
