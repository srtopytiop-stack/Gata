package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpatialMemorySolverTest {

    @Before
    fun resetGrid() {
        SpatialMemorySolver.resetGrid()
    }

    @Test
    fun solveFromTarget_isIsotropicStrictlyScaledByScreenHeightNotWidth() {
        val swipe16by9 = SpatialMemorySolver.solveFromTarget(
            screenWidth = 1920f,
            screenHeight = 1080f,
            targetNormX = 0.72f,
            targetNormY = 0.60f,
            random = Random(77),
        )
        val swipe20by9 = SpatialMemorySolver.solveFromTarget(
            screenWidth = 2400f,
            screenHeight = 1080f,
            targetNormX = 0.72f,
            targetNormY = 0.60f,
            random = Random(77),
        )

        assertEquals(swipe16by9.pullRadiusPx, swipe20by9.pullRadiusPx, 0.01f)
        assertEquals(swipe16by9.launchAngleRad, swipe20by9.launchAngleRad, 0.001f)
    }

    @Test
    fun interpolate_performsSmoothBilinearBlendingAcross4NearestCells() {
        val c00 = SpatialMemorySolver.cellAt(2, 1)
        val c10 = SpatialMemorySolver.cellAt(3, 1)
        val c01 = SpatialMemorySolver.cellAt(2, 2)
        val c11 = SpatialMemorySolver.cellAt(3, 2)

        val midNormX = SpatialMemorySolver.PLAYFIELD_X_MIN +
            (2.5f / (SpatialMemorySolver.GRID_COLS - 1)) *
            (SpatialMemorySolver.PLAYFIELD_X_MAX - SpatialMemorySolver.PLAYFIELD_X_MIN)
        val midNormY = SpatialMemorySolver.PLAYFIELD_Y_MIN +
            (1.5f / (SpatialMemorySolver.GRID_ROWS - 1)) *
            (SpatialMemorySolver.PLAYFIELD_Y_MAX - SpatialMemorySolver.PLAYFIELD_Y_MIN)

        val interp = SpatialMemorySolver.interpolate(midNormX, midNormY)
        val expectedPull = (c00.pullRadiusH + c10.pullRadiusH + c01.pullRadiusH + c11.pullRadiusH) / 4f
        val expectedAngle = (c00.angleDeg + c10.angleDeg + c01.angleDeg + c11.angleDeg) / 4f

        assertEquals(expectedPull, interp.pullRadiusH, 0.0005f)
        assertEquals(expectedAngle, interp.angleDeg, 0.01f)
    }

    @Test
    fun learnFromImpact_adjustsLocalCellsAndPersistsInSharedPreferences() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val targetX = 0.74f
        val targetY = 0.76f
        val before = SpatialMemorySolver.interpolate(targetX, targetY)

        // Overshot (impactX > targetX) -> local pullRadiusH decreases
        SpatialMemorySolver.learnFromImpact(
            targetX = targetX,
            targetY = targetY,
            impactX = 0.88f,
            impactY = 0.76f,
            enemyDisappeared = false,
            context = context,
        )
        val afterOvershoot = SpatialMemorySolver.interpolate(targetX, targetY)
        assertTrue(afterOvershoot.pullRadiusH < before.pullRadiusH)

        // Short (impactX < targetX) -> local pullRadiusH increases
        SpatialMemorySolver.learnFromImpact(
            targetX = targetX,
            targetY = targetY,
            impactX = 0.52f,
            impactY = 0.76f,
            enemyDisappeared = false,
            context = context,
        )
        val afterShort = SpatialMemorySolver.interpolate(targetX, targetY)
        assertTrue(afterShort.pullRadiusH > afterOvershoot.pullRadiusH)

        // Verify SharedPreferences persistence
        SpatialMemorySolver.resetGrid(context = null)
        assertEquals(before.pullRadiusH, SpatialMemorySolver.interpolate(targetX, targetY).pullRadiusH, 0.0001f)
        SpatialMemorySolver.loadGrid(context)
        assertEquals(afterShort.pullRadiusH, SpatialMemorySolver.interpolate(targetX, targetY).pullRadiusH, 0.0001f)
    }
}
