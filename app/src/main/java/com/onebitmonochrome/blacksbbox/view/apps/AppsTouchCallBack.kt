package com.onebitmonochrome.blacksbbox.view.apps

import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import android.util.Log

class AppsTouchCallBack(
    // Nhan Ban Ao 1.5: optional hooks, used only by the merged "all
    // instances" grid. Defaults keep the per-space grids' behaviour
    // bit-for-bit identical to before (long-press drag off, no hooks).
    // [onMoveBlock] stays the LAST parameter so existing call sites that
    // pass it as a trailing lambda keep compiling unchanged.
    private val longPressDrag: Boolean = false,
    private val onDragStarted: ((RecyclerView.ViewHolder) -> Unit)? = null,
    private val onDragCleared: ((RecyclerView.ViewHolder) -> Unit)? = null,
    private val onMoveBlock: (from: Int, to: Int) -> Unit
) : ItemTouchHelper.Callback() {

    companion object {
        private const val TAG = "AppsTouchCallBack"
    }

    override fun getMovementFlags(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder
    ): Int {
        return try {
            makeMovementFlags(
                ItemTouchHelper.UP or ItemTouchHelper.DOWN or 
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 
                0
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error getting movement flags: ${e.message}")
            
            makeMovementFlags(0, 0)
        }
    }

    override fun onMove(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
        target: RecyclerView.ViewHolder
    ): Boolean {
        return try {
            val fromPosition = viewHolder.bindingAdapterPosition
            val toPosition = target.bindingAdapterPosition
            
            
            if (fromPosition == RecyclerView.NO_POSITION || toPosition == RecyclerView.NO_POSITION) {
                Log.w(TAG, "Invalid positions: from=$fromPosition, to=$toPosition")
                false
            } else if (fromPosition == toPosition) {
                
                false
            } else {
                
                onMoveBlock(fromPosition, toPosition)
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in onMove: ${e.message}")
            false
        }
    }

    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
        
    }

    override fun isLongPressDragEnabled(): Boolean {
        // Keep long-press available for popup menu interactions.
        // Nhan Ban Ao 1.5: only the merged grid opted in (longPressDrag =
        // true); it dismissed its popup menu the moment a drag actually
        // started, the same resolution the space grids use via
        // AppsFragment.interceptTouch(). Nhan Ban Ao 1.6: the space grids
        // opt in too; 1.7 removed the merged grid, leaving this callback
        // serving the space grids only.
        return longPressDrag
    }

    override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
        try {
            super.onSelectedChanged(viewHolder, actionState)
            
            when (actionState) {
                ItemTouchHelper.ACTION_STATE_DRAG -> {

                    viewHolder?.itemView?.alpha = 0.8f
                    // Nhan Ban Ao 1.5: merged-grid drag bookkeeping hook.
                    viewHolder?.let { holder ->
                        try {
                            onDragStarted?.invoke(holder)
                        } catch (e: Exception) {
                            Log.e(TAG, "Error in onDragStarted hook: ${e.message}")
                        }
                    }
                }
                ItemTouchHelper.ACTION_STATE_IDLE -> {
                    
                    viewHolder?.itemView?.alpha = 1.0f
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in onSelectedChanged: ${e.message}")
        }
    }

    override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
        try {
            super.clearView(recyclerView, viewHolder)

            viewHolder.itemView.alpha = 1.0f
            // Nhan Ban Ao 1.5: merged-grid end-of-drag hook (fires once the
            // dragged view settles, whether it moved or not).
            try {
                onDragCleared?.invoke(viewHolder)
            } catch (e: Exception) {
                Log.e(TAG, "Error in onDragCleared hook: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in clearView: ${e.message}")
        }
    }

    override fun canDropOver(
        recyclerView: RecyclerView,
        current: RecyclerView.ViewHolder,
        target: RecyclerView.ViewHolder
    ): Boolean {
        return try {
            
            val targetPosition = target.bindingAdapterPosition
            targetPosition != RecyclerView.NO_POSITION
        } catch (e: Exception) {
            Log.e(TAG, "Error in canDropOver: ${e.message}")
            false
        }
    }
}