import { Controller, Get, Param, Post } from '@nestjs/common';
import { UserRole } from '@prisma/client';
import { CurrentUser } from '../common/decorators/current-user.decorator';
import { Roles } from '../common/decorators/roles.decorator';
import type { AuthUser } from '../auth/auth.types';
import { StaffNotificationsService } from './staff-notifications.service';

@Controller('notifications')
@Roles(UserRole.OWNER, UserRole.MANAGER, UserRole.AGENT)
export class StaffNotificationsController {
  constructor(private readonly notifications: StaffNotificationsService) {}

  @Get()
  async list(@CurrentUser() user: AuthUser) {
    const tenantId = user.tenantId!;
    const [items, unread] = await Promise.all([
      this.notifications.listForTenant(tenantId),
      this.notifications.unreadCount(tenantId),
    ]);
    return { unread, items };
  }

  @Post('read-all')
  markAllRead(@CurrentUser() user: AuthUser) {
    return this.notifications.markAllRead(user.tenantId!);
  }

  @Post(':id/read')
  markRead(@CurrentUser() user: AuthUser, @Param('id') id: string) {
    return this.notifications.markRead(user.tenantId!, id);
  }
}
