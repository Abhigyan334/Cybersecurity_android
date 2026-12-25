package dev.ldah.harness

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D42 rung 1c: one trivial test that exercises the Robolectric runner.
 * No Android-framework logic to test yet.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RobolectricSmokeTest {

    @Test
    fun robolectricRunnerRunsOnApi35() {
        assertEquals(35, Build.VERSION.SDK_INT)
    }
}
