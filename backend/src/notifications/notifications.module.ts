import { Global, Module } from '@nestjs/common';
import { EmailService } from './email.service';
import { PushService } from './push.service';
import { SmsService } from './sms.service';
import { VoiceService } from './voice.service';
import { StaffNotificationsController } from './staff-notifications.controller';
import { StaffNotificationsService } from './staff-notifications.service';

@Global()
@Module({
  controllers: [StaffNotificationsController],
  providers: [
    PushService,
    SmsService,
    VoiceService,
    EmailService,
    StaffNotificationsService,
  ],
  exports: [
    PushService,
    SmsService,
    VoiceService,
    EmailService,
    StaffNotificationsService,
  ],
})
export class NotificationsModule {}
