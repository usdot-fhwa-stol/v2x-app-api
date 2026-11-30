package usdot.v2x.app.api.repositories.provider;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.provider.MqttProvider;

@Repository
public interface MqttProviderRepository extends JpaRepository<MqttProvider, Long> {

    /** Finds a provider by key, including soft-deleted ones. */
    Optional<MqttProvider> findByProviderKey(String providerKey);

    Optional<MqttProvider> findByProviderKeyAndIsActiveTrue(String providerKey);

    List<MqttProvider> findAllByIsActiveTrueOrderByPriorityAscProviderKeyAsc();

    List<MqttProvider> findAllByIsActiveTrueAndEnabledTrueOrderByPriorityAscProviderKeyAsc();
}
