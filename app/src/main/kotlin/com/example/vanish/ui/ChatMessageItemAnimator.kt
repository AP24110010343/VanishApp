package com.example.vanish.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.RecyclerView

/**
 * Smooth, Apple-like item animator for chat message lists.
 *
 * - Swiped messages fly out at the speed of the finger; other deletes shrink gently and fade out.
 * - Remaining messages glide smoothly into the gap using a fluid deceleration curve.
 * - Change animations are disabled to avoid cross-fade flicker on reply bounce-back.
 */
class ChatMessageItemAnimator : DefaultItemAnimator() {

    private data class MoveInfo(
        val holder: RecyclerView.ViewHolder,
        val fromX: Int,
        val fromY: Int,
        val toX: Int,
        val toY: Int
    )

    private val pendingRemovals = ArrayList<RecyclerView.ViewHolder>()
    private val pendingMoves = ArrayList<MoveInfo>()
    private val runningRemovals = ArrayList<RecyclerView.ViewHolder>()
    private val runningMoves = ArrayList<RecyclerView.ViewHolder>()

    private val removeInterpolator = DecelerateInterpolator()
    private val moveInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    init {
        supportsChangeAnimations = false
        removeDuration = REMOVE_DURATION_MS
        moveDuration = MOVE_DURATION_MS
        addDuration = ADD_DURATION_MS
    }

    override fun animateRemove(holder: RecyclerView.ViewHolder): Boolean {
        endAnimation(holder)
        pendingRemovals.add(holder)
        return true
    }

    override fun animateMove(
        holder: RecyclerView.ViewHolder,
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int
    ): Boolean {
        val view = holder.itemView
        val startX = fromX + view.translationX.toInt()
        val startY = fromY + view.translationY.toInt()
        endAnimation(holder)
        val deltaX = toX - startX
        val deltaY = toY - startY
        if (deltaX == 0 && deltaY == 0) {
            dispatchMoveFinished(holder)
            return false
        }
        if (deltaX != 0) {
            view.translationX = (-deltaX).toFloat()
        }
        if (deltaY != 0) {
            view.translationY = (-deltaY).toFloat()
        }
        pendingMoves.add(MoveInfo(holder, startX, startY, toX, toY))
        return true
    }

    override fun runPendingAnimations() {
        val removalsPending = pendingRemovals.isNotEmpty()
        val movesPending = pendingMoves.isNotEmpty()

        if (removalsPending) {
            for (holder in pendingRemovals) {
                animateRemoveImpl(holder)
            }
            pendingRemovals.clear()
        }

        if (movesPending) {
            val moves = ArrayList(pendingMoves)
            pendingMoves.clear()
            for (move in moves) {
                animateMoveImpl(move.holder, move.fromX, move.fromY, move.toX, move.toY)
            }
        }

        // Delegate add/change animations to DefaultItemAnimator.
        super.runPendingAnimations()
    }

    protected fun animateRemoveImpl(holder: RecyclerView.ViewHolder) {
        val view = holder.itemView
        runningRemovals.add(holder)
        val flyOut = view.getTag(com.example.vanish.R.id.message_fly_out) as? MessageSwipeHelper.FlyOut
        // Gently hold a soft red tint on the bubble while it fades out so the
        // delete transition dissolves smoothly instead of popping off abruptly.
        view.findViewById<android.view.View>(com.example.vanish.R.id.bubble_container)?.background?.mutate()?.colorFilter =
            android.graphics.PorterDuffColorFilter(0x8CD93025.toInt(), android.graphics.PorterDuff.Mode.SRC_ATOP)
        // A flying message stays visible until it has passed the edge.
        val animation = view.animate().alpha(if (flyOut != null) 0.5f else 0f)
        if (flyOut != null) animation.translationX(flyOut.toX).setDuration(flyOut.durationMs)
        else animation.scaleX(REMOVE_SCALE_X).scaleY(REMOVE_SCALE_Y).setDuration(removeDuration)
        animation
            .setInterpolator(removeInterpolator)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationStart(animation: Animator) {
                    dispatchRemoveStarting(holder)
                }

                override fun onAnimationCancel(animation: Animator) {
                    resetView(view)
                }

                override fun onAnimationEnd(animation: Animator) {
                    view.animate().setListener(null)
                    resetView(view)
                    dispatchRemoveFinished(holder)
                    runningRemovals.remove(holder)
                    dispatchFinishedWhenDone()
                }
            })
            .start()
    }

    protected fun animateMoveImpl(
        holder: RecyclerView.ViewHolder,
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int
    ) {
        val view = holder.itemView
        val deltaX = toX - fromX
        val deltaY = toY - fromY
        runningMoves.add(holder)

        val animation = view.animate()
        if (deltaX != 0) {
            animation.translationX(0f)
        }
        if (deltaY != 0) {
            animation.translationY(0f)
        }
        animation
            .setDuration(moveDuration)
            .setInterpolator(moveInterpolator)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationStart(animation: Animator) {
                    dispatchMoveStarting(holder)
                }

                override fun onAnimationCancel(animation: Animator) {
                    if (deltaX != 0) view.translationX = 0f
                    if (deltaY != 0) view.translationY = 0f
                }

                override fun onAnimationEnd(animation: Animator) {
                    view.animate().setListener(null)
                    dispatchMoveFinished(holder)
                    runningMoves.remove(holder)
                    dispatchFinishedWhenDone()
                }
            })
            .start()
    }

    override fun endAnimation(item: RecyclerView.ViewHolder) {
        val view = item.itemView
        view.animate().cancel()

        if (pendingMoves.removeAll { it.holder === item }) {
            view.translationX = 0f
            view.translationY = 0f
            dispatchMoveFinished(item)
        }
        if (pendingRemovals.remove(item)) {
            resetView(view)
            dispatchRemoveFinished(item)
        }
        super.endAnimation(item)
        dispatchFinishedWhenDone()
    }

    override fun endAnimations() {
        for (i in pendingMoves.indices.reversed()) {
            val move = pendingMoves[i]
            val view = move.holder.itemView
            view.translationX = 0f
            view.translationY = 0f
            dispatchMoveFinished(move.holder)
            pendingMoves.removeAt(i)
        }
        for (i in pendingRemovals.indices.reversed()) {
            val holder = pendingRemovals[i]
            resetView(holder.itemView)
            dispatchRemoveFinished(holder)
            pendingRemovals.removeAt(i)
        }
        for (i in runningMoves.indices.reversed()) {
            runningMoves[i].itemView.animate().cancel()
        }
        for (i in runningRemovals.indices.reversed()) {
            runningRemovals[i].itemView.animate().cancel()
        }
        super.endAnimations()
    }

    override fun isRunning(): Boolean {
        return pendingRemovals.isNotEmpty() ||
            pendingMoves.isNotEmpty() ||
            runningRemovals.isNotEmpty() ||
            runningMoves.isNotEmpty() ||
            super.isRunning()
    }

    private fun resetView(view: android.view.View) {
        view.setTag(com.example.vanish.R.id.message_fly_out, null)
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationX = 0f
        view.translationY = 0f
        view.findViewById<android.view.View>(com.example.vanish.R.id.bubble_container)?.background?.colorFilter = null
    }

    private fun dispatchFinishedWhenDone() {
        if (!isRunning) {
            dispatchAnimationsFinished()
        }
    }

    companion object {
        private const val REMOVE_DURATION_MS = 200L
        private const val MOVE_DURATION_MS = 240L
        private const val ADD_DURATION_MS = 200L
        private const val REMOVE_SCALE_X = 0.90f
        private const val REMOVE_SCALE_Y = 0.84f
    }
}
