package org.idubinov.termfind.repositories;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class IndexingJobRepository {
    public record Job(long id, long bookId, String status, int attempts, String error, OffsetDateTime updatedAt) {}
    public record Claim(long id, long bookId, UUID token) {}

    private final JdbcClient jdbc;

    public IndexingJobRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long enqueue(long bookId) {
        jdbc.sql("insert into indexing_jobs (book_id, status) values (:book, 'PENDING') on conflict do nothing")
                .param("book", bookId).update();
        return forBook(bookId).orElseThrow().id();
    }

    @Transactional
    public Optional<Claim> claim() {
        jdbc.sql("""
                update indexing_jobs set status = 'FAILED', error = 'Worker lease expired',
                    lease_until = null, token = null, updated_at = now()
                where status = 'RUNNING' and lease_until <= now() and attempts = 3
                """).update();
        return jdbc.sql("""
                with pick as (
                    select id from indexing_jobs
                    where (status = 'PENDING' and available_at <= now())
                       or (status = 'RUNNING' and lease_until <= now() and attempts < 3)
                    order by available_at, id limit 1 for update skip locked
                )
                update indexing_jobs j set status = 'RUNNING', attempts = attempts + 1,
                    lease_until = now() + interval '5 minutes', token = :token, updated_at = now()
                from pick where j.id = pick.id returning j.id, j.book_id, j.token
                """).param("token", UUID.randomUUID())
                .query((r, i) -> new Claim(r.getLong(1), r.getLong(2), r.getObject(3, UUID.class)))
                .optional();
    }

    public boolean ownsLease(Claim claim) {
        return jdbc.sql("""
                select id from indexing_jobs where id = :id and token = :token
                    and status = 'RUNNING' and lease_until > now() for update
                """).params(Map.of("id", claim.id(), "token", claim.token()))
                .query(Long.class).optional().isPresent();
    }

    public void complete(Claim claim) {
        jdbc.sql("""
                update indexing_jobs set status = 'COMPLETED', token = null, lease_until = null,
                    error = null, updated_at = now() where id = :id and token = :token
                """).params(Map.of("id", claim.id(), "token", claim.token())).update();
    }

    public void fail(Claim claim, String error) {
        jdbc.sql("""
                update indexing_jobs set status = case when attempts = 3 then 'FAILED' else 'PENDING' end,
                    available_at = now() + make_interval(secs => 5 * attempts * attempts),
                    token = null, lease_until = null, error = :error, updated_at = now()
                where id = :id and token = :token and status = 'RUNNING'
                """).params(Map.of("id", claim.id(), "token", claim.token(), "error", error)).update();
    }

    public boolean retry(long id) {
        return jdbc.sql("""
                update indexing_jobs set status = 'PENDING', attempts = 0, available_at = now(),
                    error = null, updated_at = now() where id = :id and status = 'FAILED'
                """).param("id", id).update() == 1;
    }

    public Optional<Job> find(long id) {
        return jdbc.sql("select * from indexing_jobs where id = :id").param("id", id).query(Job.class).optional();
    }

    public Optional<Job> forBook(long bookId) {
        return jdbc.sql("select * from indexing_jobs where book_id = :id")
                .param("id", bookId).query(Job.class).optional();
    }

    public List<Job> recent(int limit, long offset) {
        return jdbc.sql("select * from indexing_jobs order by id desc limit :limit offset :offset")
                .param("limit", limit).param("offset", offset).query(Job.class).list();
    }

    public long count(String status) {
        return jdbc.sql("select count(*) from indexing_jobs where status = :status")
                .param("status", status).query(Long.class).single();
    }
}
