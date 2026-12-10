-- Run as the DBA on the dedicated MySQL instance from the previous installation.
ALTER USER IF EXISTS 'app_backup'@'%' ACCOUNT LOCK;
