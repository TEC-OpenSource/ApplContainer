-- Synchronize changes from DBA provisioning connections with in-flight application requests.
DELIMITER //
CREATE TRIGGER hr_data.users_insert BEFORE INSERT ON hr_data.users FOR EACH ROW
BEGIN
 DECLARE locked_id int;
 SELECT id INTO locked_id FROM policy_data.policy_lock WHERE id=1 FOR UPDATE;
END//
CREATE TRIGGER hr_data.users_update BEFORE UPDATE ON hr_data.users FOR EACH ROW
BEGIN
 DECLARE locked_id int;
 SELECT id INTO locked_id FROM policy_data.policy_lock WHERE id=1 FOR UPDATE;
 IF OLD.main_admin AND NOT NEW.main_admin THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Protected administrator'; END IF;
END//
CREATE TRIGGER hr_data.users_delete BEFORE DELETE ON hr_data.users FOR EACH ROW
BEGIN
 DECLARE locked_id int;
 SELECT id INTO locked_id FROM policy_data.policy_lock WHERE id=1 FOR UPDATE;
 IF OLD.main_admin THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Protected administrator'; END IF;
END//
CREATE TRIGGER hr_data.user_attributes_insert BEFORE INSERT ON hr_data.user_attributes FOR EACH ROW
BEGIN
 DECLARE locked_id int;
 SELECT id INTO locked_id FROM policy_data.policy_lock WHERE id=1 FOR UPDATE;
END//
CREATE TRIGGER hr_data.user_attributes_update BEFORE UPDATE ON hr_data.user_attributes FOR EACH ROW
BEGIN
 DECLARE locked_id int;
 SELECT id INTO locked_id FROM policy_data.policy_lock WHERE id=1 FOR UPDATE;
END//
CREATE TRIGGER hr_data.user_attributes_delete BEFORE DELETE ON hr_data.user_attributes FOR EACH ROW
BEGIN
 DECLARE locked_id int;
 SELECT id INTO locked_id FROM policy_data.policy_lock WHERE id=1 FOR UPDATE;
END//
DELIMITER ;
