package org.caro.receiver

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.activity.ComponentActivity

/** 无协议手指时的底座降级首页：只如实显示当前无协议可用，不崩溃。 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(
            TextView(this).apply {
                text = "无协议可用"
                textSize = 22f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(18, 22, 30))
                gravity = Gravity.CENTER
            },
        )
    }
}
