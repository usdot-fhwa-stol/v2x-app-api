package usdot.v2x.app.api.repositories.provider;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.provider.MqttProviderRestEndpoint;

@Repository
public interface MqttProviderRestEndpointRepository
        extends JpaRepository<MqttProviderRestEndpoint, MqttProviderRestEndpoint.Key> {

    List<MqttProviderRestEndpoint> findAllByProviderIdOrderByNameAsc(Long providerId);

    Optional<MqttProviderRestEndpoint> findByProviderIdAndName(Long providerId, String name);
}
