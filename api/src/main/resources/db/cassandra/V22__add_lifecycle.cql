-- Optional service lifecycle; existing registrations remain available.
USE aussie;

ALTER TABLE service_registrations ADD lifecycle text;
