ALTER TABLE "${users}".users ADD COLUMN im_managed boolean NOT NULL DEFAULT false,
    ADD COLUMN im_employed boolean NOT NULL DEFAULT false,
    ADD COLUMN im_generation bigint NOT NULL DEFAULT 0,
    ADD COLUMN im_keys text;
GRANT UPDATE(im_employed,im_generation,im_keys) ON "${users}".users TO app_meta_user;

CREATE TABLE "${users}".eai_settings (
    id integer PRIMARY KEY, revision bigint NOT NULL DEFAULT 0, enabled boolean NOT NULL DEFAULT false,
    endpoint varchar(2048), system_id varchar(128), login_id varchar(128), logout_id varchar(128),
    default_ip varchar(64), timeout_seconds integer
);
INSERT INTO "${users}".eai_settings(id) VALUES(1);
CREATE TABLE "${users}".im_settings (
    id integer PRIMARY KEY, revision bigint NOT NULL DEFAULT 0,
    configuration text, sealed_password text, watermark varchar(32),
    last_success varchar(32), last_failure varchar(32), last_attempt varchar(32)
);
INSERT INTO "${users}".im_settings(id) VALUES(1);
GRANT SELECT,UPDATE ON "${users}".eai_settings TO app_meta_user;
GRANT SELECT,UPDATE ON "${users}".im_settings TO app_meta_user;
