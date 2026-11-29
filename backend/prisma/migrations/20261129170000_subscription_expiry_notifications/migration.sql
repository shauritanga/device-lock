-- In-app notices for seller staff + reminder stamps on package invoices.

CREATE TABLE "StaffNotification" (
    "id" TEXT NOT NULL,
    "tenantId" TEXT NOT NULL,
    "userId" TEXT,
    "type" TEXT NOT NULL,
    "title" TEXT NOT NULL,
    "body" TEXT NOT NULL,
    "href" TEXT,
    "readAt" TIMESTAMP(3),
    "metadata" JSONB,
    "createdAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT "StaffNotification_pkey" PRIMARY KEY ("id")
);

CREATE INDEX "StaffNotification_tenantId_createdAt_idx" ON "StaffNotification"("tenantId", "createdAt");
CREATE INDEX "StaffNotification_tenantId_readAt_idx" ON "StaffNotification"("tenantId", "readAt");

ALTER TABLE "StaffNotification" ADD CONSTRAINT "StaffNotification_tenantId_fkey" FOREIGN KEY ("tenantId") REFERENCES "Tenant"("id") ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE "StaffNotification" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "StaffNotification" USING ("tenantId" = app_current_tenant());
CREATE POLICY tenant_insert ON "StaffNotification" FOR INSERT WITH CHECK ("tenantId" = app_current_tenant());

ALTER TABLE "CollectionsInvoice" ADD COLUMN "remindedDueSoonAt" TIMESTAMP(3);
ALTER TABLE "CollectionsInvoice" ADD COLUMN "remindedPastDueAt" TIMESTAMP(3);
