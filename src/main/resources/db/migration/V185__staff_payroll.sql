-- Staff salary and attendance.
--
-- payroll_staff: a worker the shop pays (helper, delivery boy, cashier...). Separate from user logins: most workers never sign in.
--   joined_on is the first day salary counts; left_on (when set) is the last one. A worker is switched off, never deleted.
-- payroll_salary: the monthly salary from a day on. The newest row on or before a day is that day's salary, so a raise only changes
--   later days. A day's salary is the monthly salary divided by the number of days in that month.
-- payroll_absence: one row per worker per day not fully worked: ABSENT (no salary that day) or HALF_DAY (half). No row = present.
-- expense.staff_id: the worker a salary expense was paid to. What a worker is owed = salary of the finished months (less absences)
--   minus the live (not cancelled) salary expenses paid to them; paying more gives a negative balance that the next months use up.
CREATE TABLE payroll_staff (
  id          uuid PRIMARY KEY,
  name        text        NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
  mobile      text        NOT NULL DEFAULT '',
  role        text        NOT NULL DEFAULT '',
  joined_on   date        NOT NULL,
  left_on     date,
  active      boolean     NOT NULL DEFAULT true,
  note        text        NOT NULL DEFAULT '',
  created_at  timestamptz NOT NULL,
  CHECK (left_on IS NULL OR left_on >= joined_on)
);

CREATE TABLE payroll_salary (
  id             uuid PRIMARY KEY,
  staff_id       uuid        NOT NULL REFERENCES payroll_staff(id),
  monthly_paise  bigint      NOT NULL CHECK (monthly_paise >= 0),
  effective_from date        NOT NULL,
  created_by     uuid,
  created_at     timestamptz NOT NULL,
  UNIQUE (staff_id, effective_from)
);

CREATE TABLE payroll_absence (
  staff_id    uuid        NOT NULL REFERENCES payroll_staff(id),
  day         date        NOT NULL,
  kind        text        NOT NULL CHECK (kind IN ('ABSENT', 'HALF_DAY')),
  note        text        NOT NULL DEFAULT '',
  created_by  uuid,
  created_at  timestamptz NOT NULL,
  PRIMARY KEY (staff_id, day)
);
CREATE INDEX payroll_absence_day ON payroll_absence (day);

ALTER TABLE expense ADD COLUMN staff_id uuid REFERENCES payroll_staff(id);
CREATE INDEX expense_staff_paid ON expense (staff_id, paid_at) WHERE staff_id IS NOT NULL;
