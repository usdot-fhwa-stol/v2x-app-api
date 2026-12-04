package usdot.v2x.app.api.repositories.provider;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.provider.MqttProviderAclRule;

@Repository
public interface MqttProviderAclRuleRepository extends JpaRepository<MqttProviderAclRule, Long> {

    /** Finds a rule by name, including soft-deleted ones. */
    Optional<MqttProviderAclRule> findByProviderIdAndName(Long providerId, String name);

    List<MqttProviderAclRule> findAllByProviderIdAndIsActiveTrueOrderByNameAsc(Long providerId);
}
