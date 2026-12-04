package usdot.v2x.app.api.repositories.provider;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import usdot.v2x.app.api.models.provider.J2735MessageId;

@Repository
public interface J2735MessageIdRepository extends JpaRepository<J2735MessageId, String> {
}
