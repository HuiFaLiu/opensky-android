package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RedundantWaitAndValidationV550Test {

    @Test
    fun validateRejectsBlankSystemActionAndAcceptsValidName() {
        val nullError = ActionValidator.validate(ActionStep(action = MobileAction.SYSTEM_ACTION, text = null))
        assertEquals("Missing system action name", nullError)

        val emptyError = ActionValidator.validate(ActionStep(action = MobileAction.SYSTEM_ACTION, text = ""))
        assertEquals("Missing system action name", emptyError)

        val blankError = ActionValidator.validate(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "   "))
        assertEquals("Missing system action name", blankError)

        val valid = ActionValidator.validate(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "back"))
        assertNull(valid)
    }

    @Test
    fun validateRejectsNullClickNumberAndAcceptsValidNumber() {
        val nullError = ActionValidator.validate(ActionStep(action = MobileAction.CLICK_NUMBER, number = null))
        assertNotNull(nullError)

        val valid = ActionValidator.validate(ActionStep(action = MobileAction.CLICK_NUMBER, number = 5))
        assertNull(valid)
    }

    @Test
    fun validateStillAcceptsValidPinch() {
        val valid = ActionValidator.validate(
            ActionStep(action = MobileAction.PINCH, x = 500, y = 500, scale = 1.8f)
        )
        assertNull(valid)
    }

    @Test
    fun shouldSkipRedundantWaitMatchesOnlyWaitAfterSwipeOrScroll() {
        val waitStep = ActionStep(action = MobileAction.WAIT, durationMs = 1200)
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.SWIPE, waitStep))
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.SCROLL, waitStep))
        assertFalse(ActionValidator.shouldSkipRedundantWait(MobileAction.TAP, waitStep))
        assertFalse(ActionValidator.shouldSkipRedundantWait(null, waitStep))
        assertFalse(
            ActionValidator.shouldSkipRedundantWait(
                MobileAction.SWIPE,
                ActionStep(action = MobileAction.TAP, x = 500, y = 500)
            )
        )
    }
}
