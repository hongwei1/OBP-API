\set ON_ERROR_STOP on
-- Rows that the scheduled jobs of both builds find due, or must leave alone.
-- Each consent says in its id what it is: standard, status, when its validity ends, when it was last written to.
INSERT INTO mappedconsent (mconsentid, muserid, msecret, mstatus, mapistandard, mapiversion, mvaliduntil, mexpirationdatetime,
  updatedat, createdat, mnote, consent_reference_id, mrecurringindicator, mfrequencyperday, mjsonwebtoken, mstatusupdatedatetime)
SELECT left(concat_ws('-', s.name, s.status, v.name, u.name), 36), (SELECT userid_ FROM resourceuser ORDER BY id LIMIT 1), gen_random_uuid()::text,
  s.status, s.standard, '1.3', current_date + v.days, now() + v.days * interval '1 day' + interval '1 minute' * sign(v.days - 0.5),
  CASE u.name WHEN 'old' THEN now() - interval '3 days' WHEN 'new' THEN now() + interval '1 hour' END, now() - interval '5 days',
  CASE u.name WHEN 'old' THEN 'kept note' END, gen_random_uuid()::text, NULLIF(u.name = 'old', false), NULL, NULL, NULL
FROM (VALUES ('bg', 'received', 'BG'), ('bg', 'valid', 'BG'), ('bg', 'VALID', 'BG'), ('obp', 'ACCEPTED', 'obp'), ('obp', 'INITIATED', 'obp'),
             ('uk', 'AUTHORISED', 'UKOpenBanking'), ('no', 'valid', NULL)) AS s(name, status, standard),
     (VALUES ('past', -2), ('today', 0), ('next', 2), ('none', NULL)) AS v(name, days),
     (VALUES ('old'), ('new'), ('null')) AS u(name);

INSERT INTO mappedtransactionrequest (mtransactionrequestid, mstatus, mtype, mfrom_bankid, mfrom_accountid, mbody_value_currency, mbody_value_amount,
  mcharge_currency, mcharge_amount, mstartdate, menddate, updatedat, createdat, mchallenge_allowedattempts)
SELECT concat_ws('-', 'due', s.status, u.name), s.status, 'SANDBOX_TAN', a.bank, a.theaccountid, 'EUR', '10.00', 'EUR', '0', current_date, current_date,
  CASE u.name WHEN 'old' THEN now() - interval '3 days' WHEN 'new' THEN now() + interval '1 hour' END, now() - interval '5 days',
  CASE u.name WHEN 'old' THEN 3 END
FROM (VALUES ('RCVD'), ('PENDING'), ('INITIATED'), ('COMPLETED'), ('IN_PROGRESS')) AS s(status), (VALUES ('old'), ('new'), ('null')) AS u(name),
     (SELECT bank, theaccountid FROM mappedbankaccount ORDER BY id LIMIT 1) AS a;

INSERT INTO metric (correlationid, url, date_c, verb, duration, httpcode, username, responsebody, appname, userid)
SELECT 'due-' || n, CASE n % 4 WHEN 0 THEN repeat('u', 2000) WHEN 1 THEN NULL ELSE '/obp/v5.0.0/due/' || n END, now() - interval '400 days',
  CASE WHEN n % 3 > 0 THEN 'GET' END, NULLIF(n % 5, 0), NULLIF(n % 2, 0) * 200, 'Jürgen "the" O''Neill \ 😀', NULLIF(repeat('r', n * 100), ''), NULL, NULL
FROM generate_series(0, 11) AS n;
INSERT INTO metric (correlationid, url, date_c) VALUES ('due-twice', '/a', now() - interval '401 days'), ('due-twice', '/b', now() - interval '401 days'),
  ('', '/empty', now() - interval '402 days'), ('due-no-date', '/c', NULL), ('due-kept', '/d', now() - interval '1 day');
INSERT INTO metricarchive (metricid, correlationid, url, date_c) VALUES (-1, 'archive-out', '/e', now() - interval '3000 days'),
  (-2, 'archive-kept', '/f', now() - interval '500 days'), (-3, 'archive-no-date', '/g', NULL);

-- The lock of an instance that was stopped in the middle of a job.
INSERT INTO jobscheduler (jobid, name, apiinstanceid, createdat, updatedat)
VALUES ('abandoned', 'MetricsArchiveScheduler', 'gone', now() - interval '2 hours', now() - interval '2 hours');
