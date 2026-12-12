-- A delivery address in parts: house / flat number, society or building, landmark, post office and city
-- (area and pincode already have their own columns). All optional so older addresses stay valid; line1 keeps
-- the house number and society joined, for older app versions and order snapshots.
alter table address add column house_no varchar(60);
alter table address add column society varchar(120);
alter table address add column landmark varchar(120);
alter table address add column post_office varchar(80);
alter table address add column city varchar(80);
