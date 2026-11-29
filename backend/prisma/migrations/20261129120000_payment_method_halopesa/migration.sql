-- HaloPesa (Halotel) as its own collection channel, distinct from the MPESA placeholder.
ALTER TYPE "PaymentMethod" ADD VALUE IF NOT EXISTS 'HALOPESA';
