package com.tauru.astrbotphoneagent.logic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRelayServiceTest {
    @Test fun filtersCodeNoticesInEitherField() {
        assertTrue(NotificationRelayService.sensitiveNotification("验证码", "123456"))
        assertTrue(NotificationRelayService.sensitiveNotification("Sign in", "Your OTP is 123456"))
        assertFalse(NotificationRelayService.sensitiveNotification("会议提醒", "下午三点开会"))
    }
}
