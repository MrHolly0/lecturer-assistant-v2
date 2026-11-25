DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'content_worker') THEN
        GRANT INSERT ON content.slide_notes TO content_worker;
    END IF;
END $$;
