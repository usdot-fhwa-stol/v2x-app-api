package usdot.v2x.app.api.repositories.broker;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.broker.MqttBrokerUser;

@Repository
public interface MqttBrokerUserRepository extends JpaRepository<MqttBrokerUser, Long> {

    Optional<MqttBrokerUser> findByUsername(String username);

    List<MqttBrokerUser> findAllByOrderByUsernameAsc();

    /** Usernames of the users that have the role, sorted. */
    List<MqttBrokerUser> findAllByRoles_NameOrderByUsernameAsc(String roleName);
}
