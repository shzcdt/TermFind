package org.idubinov.termfind.repositories;

import org.idubinov.termfind.models.BookRequest;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface BookRequestRepository extends JpaRepository<BookRequest, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from BookRequest r where r.id = :id")
    Optional<BookRequest> lockById(@Param("id") Long id);

    boolean existsByFileHashAndStatus(String fileHash, BookRequest.Status status);

    List<BookRequest> findByStatusOrderByIdAsc(BookRequest.Status status);

    List<BookRequest> findByStatusOrderByIdAsc(BookRequest.Status status, Pageable pageable);
}
