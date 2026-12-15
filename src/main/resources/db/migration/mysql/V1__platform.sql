CREATE TABLE hr_data.users (
 id bigint PRIMARY KEY AUTO_INCREMENT, username varchar(100) NOT NULL UNIQUE,
 password_hash varchar(100) NOT NULL, role varchar(10) NOT NULL CHECK (role IN ('ADMIN','USER')),
 main_admin boolean NOT NULL DEFAULT false, active boolean NOT NULL DEFAULT true,
 main_guard tinyint GENERATED ALWAYS AS (IF(main_admin,1,NULL)) STORED UNIQUE,
 external_id varchar(255) UNIQUE, updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 CHECK (NOT main_admin OR (role='ADMIN' AND active))
);
CREATE TABLE hr_data.user_attributes (
 user_id bigint NOT NULL, attribute_key varchar(128) NOT NULL, attribute_value text,
 PRIMARY KEY(user_id,attribute_key), FOREIGN KEY(user_id) REFERENCES hr_data.users(id) ON DELETE CASCADE
);
CREATE TABLE hr_data.user_attribute_columns (position int PRIMARY KEY, attribute_key varchar(128) UNIQUE NOT NULL);
INSERT INTO hr_data.user_attribute_columns VALUES (1,'사번'),(2,'이름'),(3,'팀');
CREATE TABLE policy_data.policy_lock (id int PRIMARY KEY);
INSERT INTO policy_data.policy_lock VALUES(1);
CREATE TABLE policy_data.table_registry (
 id bigint PRIMARY KEY AUTO_INCREMENT, table_name varchar(64) NOT NULL UNIQUE, relation_id bigint NOT NULL,
 metadata_version bigint NOT NULL DEFAULT 1, public_read boolean NOT NULL DEFAULT false,
 edit_mode varchar(10) NOT NULL DEFAULT 'ATTRIBUTE' CHECK(edit_mode IN ('ATTRIBUTE','ROW'))
);
CREATE TABLE policy_data.table_permissions (
 table_id bigint NOT NULL,user_id bigint NOT NULL,PRIMARY KEY(table_id,user_id),
 FOREIGN KEY(table_id) REFERENCES policy_data.table_registry(id) ON DELETE CASCADE,
 FOREIGN KEY(user_id) REFERENCES hr_data.users(id) ON DELETE CASCADE
);
CREATE TABLE policy_data.row_permissions (table_id bigint NOT NULL,user_id bigint NOT NULL,row_key text NOT NULL);
CREATE TABLE policy_data.attribute_mappings (
 table_id bigint NOT NULL,attribute_key varchar(128) NOT NULL,column_name varchar(64) NOT NULL,active boolean NOT NULL,
 created_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),updated_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(table_id,attribute_key,column_name), FOREIGN KEY(table_id) REFERENCES policy_data.table_registry(id) ON DELETE CASCADE
);
CREATE TABLE policy_data.row_edit_grants (
 table_id bigint NOT NULL,user_id bigint NOT NULL,key_type varchar(128) NOT NULL,key_name varchar(64) NOT NULL,
 key_value varchar(512) NOT NULL,db_key varbinary(2048) NOT NULL,
 PRIMARY KEY(table_id,user_id,key_type,key_value),
 FOREIGN KEY(table_id) REFERENCES policy_data.table_registry(id) ON DELETE CASCADE,
 FOREIGN KEY(user_id) REFERENCES hr_data.users(id) ON DELETE CASCADE
);
CREATE TABLE policy_data.import_requests (
 table_id bigint NOT NULL, request_id char(36) NOT NULL,fingerprint char(64) NOT NULL,row_count int NOT NULL,
 PRIMARY KEY(table_id,request_id), FOREIGN KEY(table_id) REFERENCES policy_data.table_registry(id) ON DELETE CASCADE
);
CREATE TABLE log_data.audit_log (
 id bigint PRIMARY KEY AUTO_INCREMENT,actor_id bigint NOT NULL,table_id bigint,target_name varchar(64),row_key text,
 operation varchar(64) NOT NULL,before_value longtext,after_value longtext,result varchar(16) NOT NULL DEFAULT 'SUCCESS',
 occurred_at datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),request_id char(36),actor_role varchar(10),operation_id char(36)
);
