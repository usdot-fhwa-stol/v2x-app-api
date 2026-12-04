package usdot.v2x.app.api.repositories.provider;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.provider.MqttProviderTopicVariable;

@Repository
public interface MqttProviderTopicVariableRepository
        extends JpaRepository<MqttProviderTopicVariable, MqttProviderTopicVariable.Key> {

    List<MqttProviderTopicVariable> findAllByProviderIdOrderByNameAscValueOrderAsc(Long providerId);

    List<MqttProviderTopicVariable> findAllByProviderIdAndNameOrderByValueOrderAsc(Long providerId, String name);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM MqttProviderTopicVariable v WHERE v.providerId = :providerId AND v.name = :name")
    int deleteVariable(@Param("providerId") Long providerId, @Param("name") String name);
}
