CREATE SEQUENCE IF NOT EXISTS rl_coordinates_seq START WITH 1 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS rl_location_seq START WITH 1 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS rl_route_seq START WITH 1 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS rl_account_seq START WITH 1 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS rl_import_seq START WITH 1 INCREMENT BY 1;

CREATE TABLE IF NOT EXISTS rl_coordinates (
    id bigint PRIMARY KEY,
    x real NOT NULL,
    y real NOT NULL,
    version bigint NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS rl_location (
    id bigint PRIMARY KEY,
    x real NOT NULL,
    y real NOT NULL,
    z integer NOT NULL,
    name clob NOT NULL,
    version bigint NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS rl_route (
    id bigint PRIMARY KEY,
    name clob NOT NULL,
    coordinates_id bigint NOT NULL REFERENCES rl_coordinates(id),
    creation_date timestamp NOT NULL,
    from_id bigint REFERENCES rl_location(id),
    to_id bigint NOT NULL REFERENCES rl_location(id),
    distance real NOT NULL,
    rating real NOT NULL,
    version bigint NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS rl_account (
    id bigint PRIMARY KEY,
    username varchar(32) NOT NULL UNIQUE,
    password_hash varchar(255) NOT NULL
);

CREATE TABLE IF NOT EXISTS rl_state (
    id integer PRIMARY KEY,
    revision bigint NOT NULL
);

MERGE INTO rl_state KEY(id) VALUES (1, 0);

CREATE TABLE IF NOT EXISTS rl_import (
    id bigint PRIMARY KEY,
    username varchar(32) NOT NULL,
    status varchar(16) NOT NULL,
    added_count integer,
    file_name varchar(255),
    file_key varchar(255),
    message clob,
    created_at timestamp NOT NULL,
    CONSTRAINT rl_import_file_chk CHECK (
        file_key IS NULL OR (status = 'SUCCESS' AND TRIM(file_key) <> '' AND file_name IS NOT NULL AND TRIM(file_name) <> '')
    )
);
