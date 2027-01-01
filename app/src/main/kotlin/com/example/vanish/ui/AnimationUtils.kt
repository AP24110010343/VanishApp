package com.example.vanish.ui

import android.view.View
import android.view.animation.PathInterpolator
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/** Shared animation durations (ms), so every screen moves at the same pace. Exits are shorter than entrances. */
object Motion {
    const val EXIT = 90L
    const val FAST = 120L
    const val SHORT = 160L
    const val MEDIUM = 200L
    const val SCREEN_ENTER = 300L
    const val SCREEN_EXIT = 220L
}

/**
 * Professional Animation Suite for VanishApp.
 * Engineered to match Apple's "Fluid Physics" standard.
 */
object AnimationUtils {

    // The "Apple" Quartic Curve: Ultra-smooth deceleration
    val IOS_INTERPOLATOR = PathInterpolator(0.15f, 0f, 0.5f, 1f)
    
    // Standard Physics for UI Elements
    // Critically damped: panels settle in about a quarter second without bouncing past their edge
    const val APPLE_STIFFNESS = 900f
    const val APPLE_DAMPING = 1f

    /**
     * Applies the signature Apple "Scale-on-Touch" effect.
     * Feels tactile and responsive.
     */
    fun applyIosScaleEffect(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(Motion.EXIT).setInterpolator(IOS_INTERPOLATOR).start()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(Motion.FAST).setInterpolator(IOS_INTERPOLATOR).start()
                }
            }
            false
        }
    }

    /**
     * Creates a high-end Spring Animation for a property.
     */
    fun createSpringAnimation(
        view: View,
        property: DynamicAnimation.ViewProperty,
        finalPosition: Float,
        stiffness: Float = APPLE_STIFFNESS,
        damping: Float = APPLE_DAMPING
    ): SpringAnimation {
        return SpringAnimation(view, property, finalPosition).apply {
            spring = SpringForce(finalPosition).apply {
                this.stiffness = stiffness
                this.dampingRatio = damping
            }
        }
    }
}
