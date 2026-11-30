package usdot.v2x.app.api.repositories.provider;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.provider.MqttProviderCredential;
import usdot.v2x.app.api.models.provider.ProviderRole;

@Repository
public interface MqttProviderCredentialRepository extends JpaRepository<MqttProviderCredential, Long> {

    List<MqttProviderCredential> findAllByProviderIdOrderByCredentialRoleAsc(Long providerId);

    Optional<MqttProviderCredential> findByProviderIdAndCredentialRole(Long providerId, ProviderRole role);
}
