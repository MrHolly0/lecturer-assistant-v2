package ru.university.assistant.content.internal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import ru.university.assistant.content.api.Attachment;
import ru.university.assistant.content.api.ImportJob;
import ru.university.assistant.content.api.ImportJobStatus;
import ru.university.assistant.content.api.Lecture;
import ru.university.assistant.content.api.LectureDetails;
import ru.university.assistant.content.api.Slide;
import ru.university.assistant.content.api.SlideDeck;
import ru.university.assistant.content.api.SlideDeckDetails;
import ru.university.assistant.content.api.SlideNote;

@Repository
class ContentRepository {
    private final JdbcClient jdbc;

    ContentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void requireImportCapacity(int maximum) {
        // Short queue admission lock is independent from the shared blob/backup lock.
        jdbc.sql("select pg_advisory_xact_lock(14713, 2526)").query((rs, row) -> true).single();
        int queued = jdbc.sql("select count(*) from content.import_jobs where status in ('PENDING', 'RUNNING')")
                .query(Integer.class).single();
        if (queued >= maximum) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "Import queue is full; retry later");
        }
    }

    ImportJob createJob(UUID id, UUID courseId, StoredBlob source) {
        return createJob(id, courseId, source, "");
    }

    ImportJob createJob(UUID id, UUID courseId, StoredBlob source, String title) {
        return jdbc.sql(
                        """
                        insert into content.import_jobs (id, course_id, status, progress, source_file_ref,
                            source_filename, source_content_type, source_size_bytes, import_title)
                        values (:id, :courseId, 'PENDING', 0, :ref, :filename, :contentType, :sizeBytes, :title)
                        returning id, course_id, deck_id, status, progress, source_filename, error_message,
                            phase, processed_slides, total_slides, warning_message, created_at, updated_at
                        """)
                .param("id", id)
                .param("courseId", courseId)
                .param("ref", source.ref())
                .param("filename", source.filename())
                .param("contentType", source.contentType())
                .param("sizeBytes", source.sizeBytes())
                .param("title", title)
                .query(this::mapJob)
                .single();
    }

    Optional<ImportRetrySource> lockRetrySource(UUID courseId, UUID jobId) {
        return jdbc.sql("""
                        select id, status, progress, processed_slides, import_title,
                            source_file_ref, source_filename, source_content_type, source_size_bytes
                        from content.import_jobs
                        where course_id = :courseId and id = :jobId
                        for update
                        """)
                .param("courseId", courseId)
                .param("jobId", jobId)
                .query((rs, row) -> new ImportRetrySource(
                        rs.getObject("id", UUID.class),
                        ImportJobStatus.valueOf(rs.getString("status")),
                        rs.getInt("progress"),
                        rs.getInt("processed_slides"),
                        rs.getString("import_title"),
                        new StoredBlob(rs.getString("source_file_ref"), rs.getString("source_filename"),
                                rs.getString("source_content_type"), rs.getLong("source_size_bytes"))))
                .optional();
    }

    boolean hasActiveRetry(UUID jobId) {
        return jdbc.sql("""
                        select exists(
                            select 1 from content.import_jobs
                            where retry_of_job_id = :jobId and status in ('PENDING', 'RUNNING'))
                        """)
                .param("jobId", jobId)
                .query(Boolean.class)
                .single();
    }

    ImportJob createRetryJob(UUID id, UUID courseId, ImportRetrySource source) {
        return jdbc.sql("""
                        insert into content.import_jobs (id, course_id, status, progress, source_file_ref,
                            source_filename, source_content_type, source_size_bytes, import_title, retry_of_job_id)
                        values (:id, :courseId, 'PENDING', 0, :ref, :filename, :contentType, :sizeBytes,
                            :title, :retryOf)
                        returning id, course_id, deck_id, status, progress, source_filename, error_message,
                            phase, processed_slides, total_slides, warning_message, created_at, updated_at
                        """)
                .param("id", id)
                .param("courseId", courseId)
                .param("ref", source.source().ref())
                .param("filename", source.source().filename())
                .param("contentType", source.source().contentType())
                .param("sizeBytes", source.source().sizeBytes())
                .param("title", source.title())
                .param("retryOf", source.id())
                .query(this::mapJob)
                .single();
    }

    /** Claims only persisted work; no job can be owned by two workers. */
    Optional<ImportClaim> claimJob(UUID owner, int leaseSeconds) {
        return jdbc.sql("""
                        with next as (
                            select id from content.import_jobs where status = 'PENDING' and available_at <= now()
                            order by created_at, id for update skip locked limit 1
                        )
                        update content.import_jobs j
                        set status = 'RUNNING', worker_id = :owner, claim_token = :token,
                            lease_until = now() + make_interval(secs => :leaseSeconds),
                            attempts = attempts + 1, updated_at = now()
                        from next where j.id = next.id
                        returning j.id, j.course_id, j.import_title, j.claim_token
                        """)
                .param("owner", owner).param("token", UUID.randomUUID()).param("leaseSeconds", leaseSeconds)
                .query((rs, row) -> new ImportClaim(rs.getObject("id", UUID.class),
                        rs.getObject("course_id", UUID.class), rs.getString("import_title"),
                        rs.getObject("claim_token", UUID.class)))
                .optional();
    }

    boolean heartbeat(ImportClaim claim, int leaseSeconds) {
        return jdbc.sql("""
                        update content.import_jobs set lease_until = now() + make_interval(secs => :seconds)
                        where id = :id and claim_token = :token and status = 'RUNNING' and lease_until > now()
                        """)
                .param("seconds", leaseSeconds).param("id", claim.id()).param("token", claim.token())
                .update() == 1;
    }

    /** Fence every slide/deck write in its transaction, not just the completion ACK. */
    void requireClaim(ImportClaim claim) {
        boolean owned = jdbc.sql("""
                        select exists(select 1 from content.import_jobs where id = :id
                            and claim_token = :token and status = 'RUNNING' and lease_until > now() for update)
                        """)
                .param("id", claim.id()).param("token", claim.token()).query(Boolean.class).single();
        if (!owned) {
            throw new LostImportClaimException();
        }
    }

    int recoverExpiredJobs(int maxAttempts) {
        return jdbc.sql("""
                        with expired as (
                            select id from content.import_jobs where status = 'RUNNING' and lease_until < now()
                            order by lease_until for update skip locked limit 100
                        )
                        update content.import_jobs
                        set available_at = now() + make_interval(
                                secs => (random() * least(300, power(2, attempts)))::int),
                            status = case when attempts < :maxAttempts then 'PENDING'
                                when processed_slides > 0 then 'PARTIAL' else 'FAILED' end,
                            phase = case when attempts < :maxAttempts then 'QUEUED_RECOVERY' else 'LEASE_EXPIRED' end,
                            error_message = case when attempts < :maxAttempts then null
                                else 'Импорт прерван. Его можно повторить.' end,
                            worker_id = null, claim_token = null, lease_until = null, updated_at = now()
                        where id in (select id from expired)
                        """)
                .param("maxAttempts", maxAttempts).update();
    }

    boolean retryClaim(ImportClaim claim, int delaySeconds, int maxAttempts) {
        return jdbc.sql("""
                        update content.import_jobs set status = 'PENDING',
                            available_at = now() + make_interval(secs => :seconds), phase = 'QUEUED_RETRY',
                            worker_id = null, claim_token = null, lease_until = null, updated_at = now()
                        where id = :id and claim_token = :token and status = 'RUNNING'
                            and lease_until > now() and attempts < :maxAttempts
                        """)
                .param("seconds", delaySeconds).param("id", claim.id()).param("token", claim.token())
                .param("maxAttempts", maxAttempts).update() == 1;
    }

    int attempts(ImportClaim claim) {
        return jdbc.sql("select attempts from content.import_jobs where id = :id and claim_token = :token")
                .param("id", claim.id()).param("token", claim.token()).query(Integer.class).single();
    }

    record ImportClaim(UUID id, UUID courseId, String title, UUID token) {}

    static class LostImportClaimException extends RuntimeException {
        LostImportClaimException() {
            super("Import lease is no longer owned by this worker");
        }
    }

    Optional<ImportJob> findJob(UUID courseId, UUID jobId) {
        return jdbc.sql(
                        """
                        select id, course_id, deck_id, status, progress, source_filename, error_message,
                            phase, processed_slides, total_slides, warning_message, created_at, updated_at
                        from content.import_jobs
                        where course_id = :courseId and id = :jobId
                        """)
                .param("courseId", courseId)
                .param("jobId", jobId)
                .query(this::mapJob)
                .optional();
    }

    Optional<StoredBlob> findJobSource(UUID jobId) {
        return jdbc.sql(
                        """
                        select source_file_ref, source_filename, source_content_type, source_size_bytes
                        from content.import_jobs
                        where id = :jobId
                        """)
                .param("jobId", jobId)
                .query((rs, row) -> new StoredBlob(
                        rs.getString("source_file_ref"),
                        rs.getString("source_filename"),
                        rs.getString("source_content_type"),
                        rs.getLong("source_size_bytes")))
                .optional();
    }

    void markJob(
            UUID jobId,
            ImportJobStatus status,
            int progress,
            String phase,
            int processedSlides,
            Integer totalSlides,
            String errorMessage,
            String warningMessage,
            UUID deckId) {
        markJob(jobId, status, progress, phase, processedSlides, totalSlides, errorMessage,
                warningMessage, deckId, null);
    }

    boolean markJob(UUID jobId, ImportJobStatus status, int progress, String phase, int processedSlides,
            Integer totalSlides, String errorMessage, String warningMessage, UUID deckId, UUID claimToken) {
        return jdbc.sql(
                        """
                        update content.import_jobs
                        set status = :status, progress = :progress, error_message = :errorMessage,
                            phase = :phase, processed_slides = :processedSlides, total_slides = :totalSlides,
                            warning_message = :warningMessage, deck_id = coalesce(:deckId, deck_id),
                            updated_at = now(),
                            lease_until = case when :status = 'RUNNING' then lease_until else null end,
                            worker_id = case when :status = 'RUNNING' then worker_id else null end,
                            claim_token = case when :status = 'RUNNING' then claim_token else null end
                        where id = :jobId and (:claimToken::uuid is null or
                            (claim_token = :claimToken and status = 'RUNNING' and lease_until > now()))
                        """)
                .param("claimToken", claimToken)
                .param("jobId", jobId)
                .param("status", status.name())
                .param("progress", progress)
                .param("phase", phase)
                .param("processedSlides", processedSlides)
                .param("totalSlides", totalSlides)
                .param("errorMessage", errorMessage)
                .param("warningMessage", warningMessage)
                .param("deckId", deckId)
                .update() == 1;
    }

    int nextDeckVersion(UUID courseId, String title) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Deck version allocation requires a transaction");
        }
        // Shared by imports and copy-on-edit. The key uses the exact, case-sensitive unique-index title.
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", "deck-version:" + courseId + ":" + title).query((rs, row) -> true).single();
        Integer maxVersion = jdbc.sql(
                        """
                        select coalesce(max(version), 0)
                        from content.slide_decks
                        where course_id = :courseId and title = :title and archived = false
                        """)
                .param("courseId", courseId)
                .param("title", title)
                .query(Integer.class)
                .single();
        return maxVersion + 1;
    }

    DeckRecord createDeck(UUID deckId, UUID courseId, String title, int version, StoredBlob source, UUID jobId) {
        return jdbc.sql(
                        """
                        insert into content.slide_decks (id, course_id, title, version, source_file_ref,
                            source_filename, source_content_type, source_size_bytes, import_job_id)
                        values (:id, :courseId, :title, :version, :ref, :filename, :contentType, :sizeBytes, :jobId)
                        returning id, course_id, title, version
                        """)
                .param("id", deckId)
                .param("courseId", courseId)
                .param("title", title)
                .param("version", version)
                .param("ref", source.ref())
                .param("filename", source.filename())
                .param("contentType", source.contentType())
                .param("sizeBytes", source.sizeBytes())
                .param("jobId", jobId)
                .query(this::mapDeckRecord)
                .single();
    }

    void addSlide(UUID slideId, UUID deckId, ConvertedSlide slide) {
        UUID savedId = jdbc.sql(
                        """
                        insert into content.slides (id, deck_id, idx, image_ref, text_extract)
                        values (:id, :deckId, :idx, :imageRef, :textExtract)
                        on conflict (deck_id, idx) do update
                        set image_ref = excluded.image_ref, text_extract = excluded.text_extract
                        returning id
                        """)
                .param("id", slideId)
                .param("deckId", deckId)
                .param("idx", slide.index())
                .param("imageRef", slide.imageRef())
                .param("textExtract", slide.textExtract())
                .query(UUID.class)
                .single();
        if (slide.note() != null && !slide.note().isBlank() && savedId.equals(slideId)) {
            jdbc.sql("insert into content.slide_notes (slide_id, text) values (:id, :text)")
                    .param("id", savedId)
                    .param("text", slide.note())
                    .update();
        }
    }

    Optional<UUID> findDeckIdByJobId(UUID jobId) {
        return jdbc.sql("select id from content.slide_decks where import_job_id = :jobId")
                .param("jobId", jobId)
                .query(UUID.class)
                .optional();
    }

    List<SlideDeck> listDecks(UUID courseId) {
        return jdbc.sql(
                        """
                        select d.id, d.course_id, d.title, d.version, d.archived, d.source_filename,
                            d.created_at, count(s.id)::int as slide_count
                        from content.slide_decks d
                        left join content.slides s on s.deck_id = d.id
                        where d.course_id = :courseId
                        group by d.id
                        order by d.archived, d.created_at desc
                        """)
                .param("courseId", courseId)
                .query(this::mapDeck)
                .list();
    }

    java.util.Map<UUID, DeckThumbnail> deckThumbnails(UUID courseId) {
        return jdbc.sql("""
                        select distinct on (s.deck_id) s.deck_id, s.id, s.idx
                        from content.slides s join content.slide_decks d on d.id = s.deck_id
                        where d.course_id = :courseId order by s.deck_id, s.idx
                        """)
                .param("courseId", courseId)
                .query((rs, row) -> new DeckThumbnail(rs.getObject("deck_id", UUID.class),
                        rs.getObject("id", UUID.class), rs.getInt("idx"))).list().stream()
                .collect(java.util.stream.Collectors.toMap(DeckThumbnail::deckId, item -> item));
    }

    record DeckThumbnail(UUID deckId, UUID slideId, int idx) {}

    Optional<SlideDeckDetails> findDeck(UUID courseId, UUID deckId) {
        Optional<SlideDeck> deck = jdbc.sql(
                        """
                        select d.id, d.course_id, d.title, d.version, d.archived, d.source_filename,
                            d.created_at, count(s.id)::int as slide_count
                        from content.slide_decks d
                        left join content.slides s on s.deck_id = d.id
                        where d.course_id = :courseId and d.id = :deckId
                        group by d.id
                        """)
                .param("courseId", courseId)
                .param("deckId", deckId)
                .query(this::mapDeck)
                .optional();
        return deck.map(value -> new SlideDeckDetails(
                value.id(), value.courseId(), value.title(), value.version(),
                value.slideCount(), value.archived(), value.sourceFilename(), value.createdAt(),
                null, listSlides(value.courseId(), deckId)));
    }

    List<Slide> listSlides(UUID courseId, UUID deckId) {
        return jdbc.sql(
                        """
                        select s.id, s.deck_id, s.idx, s.text_extract,
                            n.text as note_text, n.updated_at as note_updated_at
                        from content.slides s
                        left join content.slide_notes n on n.slide_id = s.id
                        where s.deck_id = :deckId
                        order by s.idx
                        """)
                .param("deckId", deckId)
                .query((rs, rowNumber) -> mapSlide(rs, rowNumber, courseId))
                .list();
    }

    List<EditableSlideRecord> listEditableSlides(UUID deckId) {
        return jdbc.sql("""
                        select s.id, s.idx, s.image_ref, s.text_extract, n.text as note_text
                        from content.slides s
                        left join content.slide_notes n on n.slide_id = s.id
                        where s.deck_id = :deckId
                        order by s.idx
                        """)
                .param("deckId", deckId)
                .query((rs, row) -> new EditableSlideRecord(
                        rs.getObject("id", UUID.class),
                        rs.getInt("idx"),
                        rs.getString("image_ref"),
                        rs.getString("text_extract"),
                        rs.getString("note_text")))
                .list();
    }

    boolean lockDeck(UUID courseId, UUID deckId) {
        return jdbc.sql("select id from content.slide_decks where course_id = :courseId and id = :deckId for update")
                .param("courseId", courseId)
                .param("deckId", deckId)
                .query(UUID.class)
                .optional()
                .isPresent();
    }

    boolean lockDeckForReference(UUID courseId, UUID deckId) {
        return jdbc.sql("select id from content.slide_decks where course_id = :courseId and id = :deckId for share")
                .param("courseId", courseId)
                .param("deckId", deckId)
                .query(UUID.class)
                .optional()
                .isPresent();
    }

    DeckRecord copyDeck(UUID sourceDeckId, UUID newDeckId, int version) {
        return jdbc.sql("""
                        insert into content.slide_decks
                            (id, course_id, title, version, source_file_ref, source_filename,
                             source_content_type, source_size_bytes)
                        select :newDeckId, course_id, title, :version, source_file_ref, source_filename,
                               source_content_type, source_size_bytes
                        from content.slide_decks
                        where id = :sourceDeckId
                        returning id, course_id, title, version
                        """)
                .param("newDeckId", newDeckId)
                .param("sourceDeckId", sourceDeckId)
                .param("version", version)
                .query(this::mapDeckRecord)
                .single();
    }

    void copySlide(UUID newSlideId, UUID newDeckId, EditableSlideRecord source) {
        jdbc.sql("""
                        insert into content.slides (id, deck_id, idx, image_ref, text_extract)
                        values (:id, :deckId, :idx, :imageRef, :textExtract)
                        """)
                .param("id", newSlideId)
                .param("deckId", newDeckId)
                .param("idx", source.index())
                .param("imageRef", source.imageRef())
                .param("textExtract", source.textExtract())
                .update();
        if (source.noteText() != null) {
            saveNote(newSlideId, source.noteText());
        }
    }

    boolean deckHasActiveSessions(UUID deckId) {
        return jdbc.sql("""
                        select count(*)
                        from live.sessions s
                        where s.deck_id = :deckId and s.status in ('SCHEDULED', 'LIVE', 'PAUSED')
                        """)
                .param("deckId", deckId)
                .query(Long.class)
                .single() > 0;
    }

    boolean deckHasSessionHistory(UUID deckId) {
        return jdbc.sql("""
                        select count(*)
                        from live.sessions s
                        where s.deck_id = :deckId
                        """)
                .param("deckId", deckId)
                .query(Long.class)
                .single() > 0;
    }

    void relinkLectures(UUID sourceDeckId, UUID targetDeckId) {
        jdbc.sql("""
                        update live.lectures
                        set deck_id = :targetDeckId, updated_at = now()
                        where deck_id = :sourceDeckId
                        """)
                .param("sourceDeckId", sourceDeckId)
                .param("targetDeckId", targetDeckId)
                .update();
    }

    String deleteSlide(UUID deckId, UUID slideId) {
        return jdbc.sql("""
                        delete from content.slides
                        where deck_id = :deckId and id = :slideId
                        returning image_ref
                        """)
                .param("deckId", deckId)
                .param("slideId", slideId)
                .query(String.class)
                .optional()
                .orElseThrow();
    }

    void reorderSlides(UUID deckId, List<UUID> slideIds) {
        jdbc.sql("update content.slides set idx = idx + 1000000 where deck_id = :deckId")
                .param("deckId", deckId)
                .update();
        for (int index = 0; index < slideIds.size(); index++) {
            jdbc.sql("update content.slides set idx = :idx where deck_id = :deckId and id = :slideId")
                    .param("idx", index + 1)
                    .param("deckId", deckId)
                    .param("slideId", slideIds.get(index))
                    .update();
        }
    }

    boolean blobRefIsUsed(String blobRef) {
        return jdbc.sql("""
                        select exists (
                            select 1 from content.slide_decks where source_file_ref = :blobRef
                            union all
                            select 1 from content.slides where image_ref = :blobRef
                        )
                        """)
                .param("blobRef", blobRef)
                .query(Boolean.class)
                .single();
    }

    Optional<SlideRecord> findSlideRecord(UUID courseId, UUID deckId, int index) {
        return jdbc.sql(
                        """
                        select s.id, s.deck_id, s.idx, s.image_ref, s.text_extract
                        from content.slides s
                        join content.slide_decks d on d.id = s.deck_id
                        where d.course_id = :courseId and d.id = :deckId and s.idx = :idx
                        """)
                .param("courseId", courseId)
                .param("deckId", deckId)
                .param("idx", index)
                .query(this::mapSlideRecord)
                .optional();
    }

    SlideNote saveNote(UUID slideId, String text) {
        return jdbc.sql(
                        """
                        insert into content.slide_notes (slide_id, text)
                        values (:slideId, :text)
                        on conflict (slide_id) do update set text = excluded.text, updated_at = now()
                        returning slide_id, text, updated_at
                        """)
                .param("slideId", slideId)
                .param("text", text)
                .query(this::mapNote)
                .single();
    }

    void deleteNote(UUID slideId) {
        jdbc.sql("delete from content.slide_notes where slide_id = :slideId")
                .param("slideId", slideId)
                .update();
    }

    void archiveDeck(UUID courseId, UUID deckId) {
        jdbc.sql(
                        """
                        update content.slide_decks
                        set archived = true
                        where course_id = :courseId and id = :deckId
                        """)
                .param("courseId", courseId)
                .param("deckId", deckId)
                .update();
    }

    void restoreDeck(UUID courseId, UUID deckId) {
        jdbc.sql(
                        """
                        update content.slide_decks
                        set archived = false
                        where course_id = :courseId and id = :deckId
                        """)
                .param("courseId", courseId)
                .param("deckId", deckId)
                .update();
    }

    boolean activeDeckVersionExists(UUID courseId, String title, int version, UUID exceptDeckId) {
        return jdbc.sql(
                        """
                        select count(*)
                        from content.slide_decks
                        where course_id = :courseId
                            and title = :title
                            and version = :version
                            and archived = false
                            and id <> :exceptDeckId
                        """)
                .param("courseId", courseId)
                .param("title", title)
                .param("version", version)
                .param("exceptDeckId", exceptDeckId)
                .query(Long.class)
                .single()
                > 0;
    }

    boolean deckHasLectures(UUID deckId) {
        return jdbc.sql("select count(*) from live.lectures where deck_id = :deckId")
                .param("deckId", deckId)
                .query(Long.class)
                .single()
                > 0;
    }

    List<String> lectureTitlesForDeck(UUID deckId) {
        return jdbc.sql("select title from live.lectures where deck_id = :deckId order by title")
                .param("deckId", deckId)
                .query(String.class)
                .list();
    }

    List<String> blobRefsForDeck(UUID courseId, UUID deckId) {
        return jdbc.sql(
                        """
                        select source_file_ref as ref
                        from content.slide_decks
                        where course_id = :courseId and id = :deckId
                        union
                        select s.image_ref as ref
                        from content.slides s
                        join content.slide_decks d on d.id = s.deck_id
                        where d.course_id = :courseId and d.id = :deckId
                        """)
                .param("courseId", courseId)
                .param("deckId", deckId)
                .query(String.class)
                .list();
    }

    void deleteDeck(UUID courseId, UUID deckId) {
        jdbc.sql(
                        """
                        delete from content.slide_decks
                        where course_id = :courseId and id = :deckId
                        """)
                .param("courseId", courseId)
                .param("deckId", deckId)
                .update();
    }

    List<Lecture> listLectures(UUID courseId) {
        return jdbc.sql(
                        """
                        select l.id, l.course_id, l.title, l.deck_id, d.title as deck_title,
                            d.version as deck_version, l.archived, l.created_at
                        from live.lectures l
                        join content.slide_decks d on d.id = l.deck_id
                        where l.course_id = :courseId
                        order by l.archived, l.created_at desc
                        """)
                .param("courseId", courseId)
                .query(this::mapLecture)
                .list();
    }

    Lecture createLecture(UUID id, UUID courseId, String title, UUID deckId, UUID createdBy) {
        jdbc.sql(
                        """
                        insert into live.lectures (id, course_id, title, deck_id, created_by)
                        values (:id, :courseId, :title, :deckId, :createdBy)
                        """)
                .param("id", id)
                .param("courseId", courseId)
                .param("title", title)
                .param("deckId", deckId)
                .param("createdBy", createdBy)
                .update();
        return findLectureSummary(courseId, id).orElseThrow();
    }

    Optional<LectureDetails> findLecture(UUID courseId, UUID lectureId) {
        return findLectureSummary(courseId, lectureId)
                .map(lecture -> new LectureDetails(
                        lecture.id(),
                        lecture.courseId(),
                        lecture.title(),
                        lecture.deckId(),
                        lecture.deckTitle(),
                        lecture.deckVersion(),
                        lecture.archived(),
                        lecture.createdAt(),
                        listAttachments(lecture.id())));
    }

    Optional<Lecture> findLectureSummary(UUID courseId, UUID lectureId) {
        return jdbc.sql(
                        """
                        select l.id, l.course_id, l.title, l.deck_id, d.title as deck_title,
                            d.version as deck_version, l.archived, l.created_at
                        from live.lectures l
                        join content.slide_decks d on d.id = l.deck_id
                        where l.course_id = :courseId and l.id = :lectureId
                        """)
                .param("courseId", courseId)
                .param("lectureId", lectureId)
                .query(this::mapLecture)
                .optional();
    }

    Lecture updateLecture(UUID courseId, UUID lectureId, String title, UUID deckId) {
        jdbc.sql(
                        """
                        update live.lectures
                        set title = :title, deck_id = :deckId
                        where course_id = :courseId and id = :lectureId
                        """)
                .param("courseId", courseId)
                .param("lectureId", lectureId)
                .param("title", title)
                .param("deckId", deckId)
                .update();
        return findLectureSummary(courseId, lectureId).orElseThrow();
    }

    void archiveLecture(UUID courseId, UUID lectureId) {
        jdbc.sql(
                        """
                        update live.lectures
                        set archived = true
                        where course_id = :courseId and id = :lectureId
                        """)
                .param("courseId", courseId)
                .param("lectureId", lectureId)
                .update();
    }

    void restoreLecture(UUID courseId, UUID lectureId) {
        jdbc.sql(
                        """
                        update live.lectures
                        set archived = false
                        where course_id = :courseId and id = :lectureId
                        """)
                .param("courseId", courseId)
                .param("lectureId", lectureId)
                .update();
    }

    boolean lectureHasSessions(UUID lectureId) {
        return jdbc.sql("select count(*) from live.sessions where lecture_id = :lectureId")
                .param("lectureId", lectureId)
                .query(Long.class)
                .single()
                > 0;
    }

    void deleteLecture(UUID courseId, UUID lectureId) {
        jdbc.sql(
                        """
                        delete from live.lectures
                        where course_id = :courseId and id = :lectureId
                        """)
                .param("courseId", courseId)
                .param("lectureId", lectureId)
                .update();
    }

    Attachment addAttachment(UUID id, UUID lectureId, StoredBlob blob) {
        return jdbc.sql(
                        """
                        insert into content.attachments (id, lecture_id, file_ref, filename, content_type, size_bytes)
                        values (:id, :lectureId, :ref, :filename, :contentType, :sizeBytes)
                        returning id, lecture_id, filename, content_type, size_bytes, created_at
                        """)
                .param("id", id)
                .param("lectureId", lectureId)
                .param("ref", blob.ref())
                .param("filename", blob.filename())
                .param("contentType", blob.contentType())
                .param("sizeBytes", blob.sizeBytes())
                .query(this::mapAttachment)
                .single();
    }

    List<Attachment> listAttachments(UUID lectureId) {
        return jdbc.sql(
                        """
                        select id, lecture_id, filename, content_type, size_bytes, created_at
                        from content.attachments
                        where lecture_id = :lectureId
                        order by created_at
                        """)
                .param("lectureId", lectureId)
                .query(this::mapAttachment)
                .list();
    }

    void deleteAttachment(UUID courseId, UUID lectureId, UUID attachmentId) {
        jdbc.sql(
                        """
                        delete from content.attachments a
                        using live.lectures l
                        where a.lecture_id = l.id
                            and l.course_id = :courseId
                            and l.id = :lectureId
                            and a.id = :attachmentId
                        """)
                .param("courseId", courseId)
                .param("lectureId", lectureId)
                .param("attachmentId", attachmentId)
                .update();
    }

    private ImportJob mapJob(ResultSet rs, int rowNumber) throws SQLException {
        return new ImportJob(
                rs.getObject("id", UUID.class),
                rs.getObject("course_id", UUID.class),
                rs.getObject("deck_id", UUID.class),
                ImportJobStatus.valueOf(rs.getString("status")),
                rs.getInt("progress"),
                rs.getString("phase"),
                rs.getInt("processed_slides"),
                rs.getObject("total_slides", Integer.class),
                rs.getString("source_filename"),
                rs.getString("error_message"),
                rs.getString("warning_message"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    record ImportRetrySource(UUID id, ImportJobStatus status, int progress, int processedSlides,
            String title, StoredBlob source) {}

    private DeckRecord mapDeckRecord(ResultSet rs, int rowNumber) throws SQLException {
        return new DeckRecord(rs.getObject("id", UUID.class), rs.getObject("course_id", UUID.class),
                rs.getString("title"), rs.getInt("version"));
    }

    private SlideDeck mapDeck(ResultSet rs, int rowNumber) throws SQLException {
        return new SlideDeck(
                rs.getObject("id", UUID.class),
                rs.getObject("course_id", UUID.class),
                rs.getString("title"),
                rs.getInt("version"),
                rs.getInt("slide_count"),
                rs.getBoolean("archived"),
                rs.getString("source_filename"),
                instant(rs, "created_at"));
    }

    private Slide mapSlide(ResultSet rs, int rowNumber, UUID courseId) throws SQLException {
        SlideNote note = rs.getString("note_text") == null
                ? null
                : new SlideNote(
                        rs.getObject("id", UUID.class),
                        rs.getString("note_text"),
                        instant(rs, "note_updated_at"));
        UUID deckId = rs.getObject("deck_id", UUID.class);
        int index = rs.getInt("idx");
        String imageUrl = "/api/v1/courses/" + courseId + "/decks/" + deckId + "/slides/" + index + "/image";
        return new Slide(
                rs.getObject("id", UUID.class), deckId, index, imageUrl, rs.getString("text_extract"), note);
    }

    private SlideRecord mapSlideRecord(ResultSet rs, int rowNumber) throws SQLException {
        return new SlideRecord(rs.getObject("id", UUID.class), rs.getObject("deck_id", UUID.class),
                rs.getInt("idx"), rs.getString("image_ref"), rs.getString("text_extract"));
    }

    private SlideNote mapNote(ResultSet rs, int rowNumber) throws SQLException {
        return new SlideNote(rs.getObject("slide_id", UUID.class), rs.getString("text"), instant(rs, "updated_at"));
    }

    private Lecture mapLecture(ResultSet rs, int rowNumber) throws SQLException {
        return new Lecture(
                rs.getObject("id", UUID.class),
                rs.getObject("course_id", UUID.class),
                rs.getString("title"),
                rs.getObject("deck_id", UUID.class),
                rs.getString("deck_title"),
                rs.getInt("deck_version"),
                rs.getBoolean("archived"),
                instant(rs, "created_at"));
    }

    private Attachment mapAttachment(ResultSet rs, int rowNumber) throws SQLException {
        return new Attachment(
                rs.getObject("id", UUID.class),
                rs.getObject("lecture_id", UUID.class),
                rs.getString("filename"),
                rs.getString("content_type"),
                rs.getLong("size_bytes"),
                instant(rs, "created_at"));
    }

    private Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getTimestamp(column).toInstant();
    }
}
