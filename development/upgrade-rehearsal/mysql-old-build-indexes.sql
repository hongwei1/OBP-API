-- The last Scala 2 build names these indexes after their columns, and MySQL refuses a name of more
-- than 64 characters, so that build stops while it starts. A MySQL deployment can only have run it
-- with the indexes made by hand under shorter names; run.sh does the same, between two starts.
-- The last two have keys longer than the 3072 bytes MySQL allows, so they cover a prefix of the
-- long column, as db.changelog-mysql.yaml does.
CREATE UNIQUE INDEX bankaccountrouting_address ON bankaccountrouting (bankid, accountroutingscheme, accountroutingaddress);
CREATE UNIQUE INDEX doubleentry_credit ON doubleentrybooktransaction (credittransactionbankid, credittransactionaccountid, credittransactionid);
CREATE UNIQUE INDEX doubleentry_debit ON doubleentrybooktransaction (debittransactionbankid, debittransactionaccountid, debittransactionid);
CREATE UNIQUE INDEX mapperaccountholders_holder ON mapperaccountholders (user_c, accountbankpermalink, accountpermalink);
CREATE UNIQUE INDEX dynamicdataorganisationaccess_grant ON dynamicdataorganisationaccess (bankid, entityname, dynamicdataid, organisationid);
CREATE UNIQUE INDEX apiproductsubscriptionattribute_id ON apiproductsubscriptionattribute (apiproductsubscriptionattributeid);
CREATE UNIQUE INDEX mappeduserauthcontext_muserid_mkey_createdat ON mappeduserauthcontext (muserid, mkey(700), createdat);
CREATE UNIQUE INDEX dynamic_entity_webhook_dynamic_entity_id_url ON dynamic_entity_webhook (dynamic_entity_id, url(500));
