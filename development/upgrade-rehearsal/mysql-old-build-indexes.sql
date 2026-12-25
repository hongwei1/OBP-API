-- The last Scala 2 build names these indexes after their columns, and MySQL refuses a name of more
-- than 64 characters, so that build stops while it starts. A MySQL deployment can only have run it
-- with the indexes made by hand under shorter names; run.sh does the same, between two starts.
CREATE UNIQUE INDEX bankaccountrouting_address ON bankaccountrouting (bankid, accountroutingscheme, accountroutingaddress);
CREATE UNIQUE INDEX doubleentry_credit ON doubleentrybooktransaction (credittransactionbankid, credittransactionaccountid, credittransactionid);
CREATE UNIQUE INDEX doubleentry_debit ON doubleentrybooktransaction (debittransactionbankid, debittransactionaccountid, debittransactionid);
CREATE UNIQUE INDEX mapperaccountholders_holder ON mapperaccountholders (user_c, accountbankpermalink, accountpermalink);
CREATE UNIQUE INDEX dynamicdataorganisationaccess_grant ON dynamicdataorganisationaccess (bankid, entityname, dynamicdataid, organisationid);
CREATE UNIQUE INDEX apiproductsubscriptionattribute_id ON apiproductsubscriptionattribute (apiproductsubscriptionattributeid);
