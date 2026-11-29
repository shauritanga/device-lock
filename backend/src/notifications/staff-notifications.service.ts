import { Injectable, NotFoundException } from '@nestjs/common';
import { Prisma } from '@prisma/client';
import { PrismaService } from '../common/prisma/prisma.service';

export type StaffNotificationType =
  | 'SUBSCRIPTION_INVOICE'
  | 'SUBSCRIPTION_DUE_SOON'
  | 'SUBSCRIPTION_PAST_DUE'
  | 'SUBSCRIPTION_LOCKED';

@Injectable()
export class StaffNotificationsService {
  constructor(private readonly prisma: PrismaService) {}

  /** Create a company-wide in-app notice (visible to every seller staff). */
  async notifyTenant(input: {
    tenantId: string;
    type: StaffNotificationType;
    title: string;
    body: string;
    href?: string;
    metadata?: Prisma.InputJsonValue;
  }) {
    return this.prisma.staffNotification.create({
      data: {
        tenantId: input.tenantId,
        type: input.type,
        title: input.title,
        body: input.body,
        href: input.href ?? '/collections',
        metadata: input.metadata,
      },
    });
  }

  listForTenant(tenantId: string, take = 30) {
    return this.prisma.staffNotification.findMany({
      where: { tenantId },
      orderBy: { createdAt: 'desc' },
      take,
    });
  }

  unreadCount(tenantId: string) {
    return this.prisma.staffNotification.count({
      where: { tenantId, readAt: null },
    });
  }

  async markRead(tenantId: string, id: string) {
    const row = await this.prisma.staffNotification.findFirst({
      where: { id, tenantId },
    });
    if (!row) throw new NotFoundException('Notification not found');
    if (row.readAt) return row;
    return this.prisma.staffNotification.update({
      where: { id },
      data: { readAt: new Date() },
    });
  }

  markAllRead(tenantId: string) {
    return this.prisma.staffNotification.updateMany({
      where: { tenantId, readAt: null },
      data: { readAt: new Date() },
    });
  }
}
