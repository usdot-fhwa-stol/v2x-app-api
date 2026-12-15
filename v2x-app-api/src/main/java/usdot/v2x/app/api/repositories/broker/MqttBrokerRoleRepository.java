package usdot.v2x.app.api.repositories.broker;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.broker.MqttBrokerRole;

@Repository
public interface MqttBrokerRoleRepository extends JpaRepository<MqttBrokerRole, Long> {

    Optional<MqttBrokerRole> findByName(String name);

    List<MqttBrokerRole> findAllByOrderByNameAsc();

    List<MqttBrokerRole> findAllByNameIn(Iterable<String> names);
}
