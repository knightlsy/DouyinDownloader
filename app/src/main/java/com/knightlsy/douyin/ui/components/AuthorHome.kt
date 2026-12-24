package com.knightlsy.douyin.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 打开作者主页：优先唤起抖音，失败走浏览器。sec_uid 为空直接返回。 */
fun openAuthorHome(context: Context, secUid: String) {
    if (secUid.isBlank()) return
    val web = "https://www.douyin.com/user/$secUid"
    val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse(web)).apply {
        setPackage("com.ss.android.ugc.aweme")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(appIntent) }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(web))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

/** 作者名：有 sec_uid 可点进主页（下划线示意），没有只展示。 */
@Composable
fun AuthorNameText(
    author: String,
    secUid: String,
    color: Color,
    modifier: Modifier = Modifier,
    fontSize: Float = 12f,
) {
    val context = LocalContext.current
    val clickable = secUid.isNotBlank() && author.isNotBlank()
    Text(
        text = "@${author.ifBlank { "未知作者" }}",
        fontSize = fontSize.sp,
        lineHeight = 17.sp,
        fontWeight = if (clickable) FontWeight.SemiBold else FontWeight.Normal,
        color = color,
        textDecoration = if (clickable) TextDecoration.Underline else null,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .then(
                if (clickable) {
                    Modifier.pressable(onClick = { openAuthorHome(context, secUid) })
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 2.dp, vertical = 4.dp),
    )
}
