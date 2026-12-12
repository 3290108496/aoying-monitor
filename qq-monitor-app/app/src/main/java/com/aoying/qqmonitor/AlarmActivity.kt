package com.aoying.qqmonitor

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.aoying.qqmonitor.databinding.ActivityAlarmBinding

class AlarmActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAlarmBinding

    private val stateListener: (AlarmSnapshot) -> Unit = { snapshot ->
        runOnUiThread {
            if (!snapshot.active) {
                finish()
            } else {
                render(snapshot)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableShowWhenLocked()
        binding = ActivityAlarmBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnStopAlarm.setOnClickListener {
            AlarmVibrationService.stopFromAnywhere(this, "点击屏幕按钮取消")
            finish()
        }

        val current = AlarmStateBus.current
        if (!current.active) {
            finish()
            return
        }
        render(current)
    }

    override fun onStart() {
        super.onStart()
        AlarmStateBus.addListener(stateListener)
    }

    override fun onStop() {
        AlarmStateBus.removeListener(stateListener)
        super.onStop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                AlarmVibrationService.stopFromAnywhere(this, "前台按音量键取消")
                finish()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun render(snapshot: AlarmSnapshot) {
        binding.tvAlarmTitle.text = snapshot.title
        binding.tvAlarmMessage.text = snapshot.message
        val min = snapshot.remainingSeconds / 60
        val sec = snapshot.remainingSeconds % 60
        binding.tvCountdown.text = String.format("剩余强震 %02d:%02d", min, sec)
    }

    @Suppress("DEPRECATION")
    private fun enableShowWhenLocked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.requestDismissKeyguard(this, null)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
