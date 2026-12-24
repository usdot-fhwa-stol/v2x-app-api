package usdot.v2x.app.api.repositories.broker;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;
import usdot.v2x.app.api.models.broker.MqttBrokerRole;

@Repository
public interface MqttBrokerRoleRepository extends JpaRepository<MqttBrokerRole, Long> {

    Optional<MqttBrokerRole> findByName(String name);

    /**
     * Locks the role until the transaction ends, so concurrent changes to it run
     * one after another. Lock it before touching its rules, or such changes can
     * deadlock.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<MqttBrokerRole> findForUpdateByName(String name);

    List<MqttBrokerRole> findAllByOrderByNameAsc();
}
