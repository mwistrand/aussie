-- Existing registrations retain transparent service-ID routing when this column is null.
USE aussie;

ALTER TABLE service_registrations ADD require_endpoint_match boolean;
