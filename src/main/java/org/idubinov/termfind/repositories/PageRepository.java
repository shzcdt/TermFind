package org.idubinov.termfind.repositories;

import org.idubinov.termfind.models.Page;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.util.List;

@Repository
public interface PageRepository extends JpaRepository<Page, Long> {

    String CANDIDATES_SQL = """
            select p.id, p.book_id, p.page_number, p.cleaned_text from pages p
            where p.search_vector @@ plainto_tsquery('pg_catalog.russian', :query)
            order by ts_rank_cd(p.search_vector, plainto_tsquery('pg_catalog.russian', :query)) desc,
                     p.book_id, p.page_number
            limit :candidateLimit
            """;

    @Query(value = CANDIDATES_SQL, nativeQuery = true)
    @QueryHints(@QueryHint(name = "jakarta.persistence.query.timeout", value = "3000"))
    List<Page> findSearchCandidates(@Param("query") String query, @Param("candidateLimit") int candidateLimit);
}
