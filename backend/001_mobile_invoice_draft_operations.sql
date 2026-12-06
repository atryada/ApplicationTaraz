CREATE TABLE IF NOT EXISTS mobile_invoice_draft_operations (
    id text PRIMARY KEY,
    store_id text NOT NULL,
    owner_id text NOT NULL,
    operation_id text NOT NULL,
    draft_id text NOT NULL,
    draft_version integer NOT NULL,
    draft_fingerprint text NOT NULL,
    signature text NOT NULL,
    result_json text NOT NULL,
    UNIQUE (store_id, owner_id, operation_id),
    UNIQUE (store_id, draft_id, draft_version)
);

