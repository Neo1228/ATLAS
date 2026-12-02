\set aid random(1, 200000)
SELECT bench_notif_cycle(md5((:aid)::text)::uuid, CASE WHEN (:aid % 2) = 0 THEN 'EMAIL_VERIFICATION' ELSE 'PASSWORD_RESET' END, false);
