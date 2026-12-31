package org.idubinov.termfind.repositories;

import org.idubinov.termfind.models.Term;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface TermRepository extends JpaRepository<Term, Long> {

    Optional<Term> findByNormalizedForm(String normalizedForm);

    interface SearchState {
        boolean getFinalized();
        long getIndexedRevision();
    }

    @Query("select t.finalized as finalized, t.indexedRevision as indexedRevision from Term t where t.normalizedForm = :normalized")
    Optional<SearchState> searchState(@Param("normalized") String normalized);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Term t where t.normalizedForm = :normalized")
    Optional<Term> lockByNormalizedForm(@Param("normalized") String normalized);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Term t where t.id = :id")
    Optional<Term> lockById(@Param("id") Long id);

    /** Термины с эскалацией: net 👎 >= 3, ещё не верифицированы и не финализированы. */
    @Query("select t from Term t where t.finalized = false and t.verified = false " +
            "and (t.upvotes - t.downvotes) <= -3")
    List<Term> findEscalated();
}
