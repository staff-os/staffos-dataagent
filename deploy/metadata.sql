-- 只用于新建的独立元数据库，业务库和平台底座库不得运行此脚本。
\set ON_ERROR_STOP on
\getenv metadata_password METADATA_PASSWORD
CREATE ROLE bi_metadata LOGIN PASSWORD :'metadata_password';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA bi AUTHORIZATION bi_metadata;
ALTER ROLE bi_metadata SET search_path=bi;
