-- One staff list: a salaried worker may also have a counter login (a CASHIER user). The link is kept here only; salary, attendance
-- and what a worker is owed do not read it. A login belongs to at most one worker.
ALTER TABLE payroll_staff ADD COLUMN login_user_id uuid REFERENCES users(id);
CREATE UNIQUE INDEX payroll_staff_login_user ON payroll_staff (login_user_id) WHERE login_user_id IS NOT NULL;
