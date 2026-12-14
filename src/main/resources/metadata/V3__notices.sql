CREATE TABLE bi_delivery (
    tenant_id BIGINT NOT NULL,
    owner_id BIGINT NOT NULL,
    subscription VARCHAR(96) NOT NULL,
    revision INTEGER NOT NULL,
    due DATE NOT NULL,
    PRIMARY KEY (tenant_id,owner_id,subscription,revision,due)
);
