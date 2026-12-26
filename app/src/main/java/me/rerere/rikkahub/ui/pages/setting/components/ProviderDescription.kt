package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.AI_302_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.APIMART_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.MARU_CODE_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.NA_API_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.SEAN_AI_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.SILICON_FLOW_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.STA1N_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.WEN_PROVIDER_ID
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import kotlin.uuid.Uuid

/** The recommendation sheet uses its own compact copy. Saved entries use the built-in description by ID. */
@Composable
internal fun ProviderSummary(id: Uuid, recommendation: Boolean = false) {
    val text = when (id) {
        STA1N_PROVIDER_ID -> "主要为 RP 玩家服务的站点"
        NA_API_PROVIDER_ID -> "OpenAI 兼容网关，优惠价提供 300+ 模型"
        APIMART_PROVIDER_ID -> "AI 图片/视频生成，GPT-Image-2 低至 $0.006/张"
        MARU_CODE_PROVIDER_ID -> if (recommendation) "自营号池，Codex 0.25x、CC 1.5x，汇率 1:1" else return
        SEAN_AI_PROVIDER_ID -> "免注册开箱即聊 · 包月畅聊 Gemini / DeepSeek / Claude / 入梦"
        WEN_PROVIDER_ID -> "主打 DeepSeek 系列，为角色扮演与长剧情打造"
        else -> return
    }
    if (recommendation) Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis) else Text(text)
}

@Composable
internal fun ProviderDescription(id: Uuid) {
    when (id) {
        APIMART_PROVIDER_ID -> {
            Text(
                text = buildAnnotatedString {
                    append(
                        "APIMart 是专注 AI 图片/视频生成的低价 API 平台，GPT-Image-2 低至 $0.006/张，1 美元可出图 160+ 张。图片、视频一套异步 API 通吃，提交任务拿 ID、回调取结果，跑批万张不超时、换模型不改代码。按量付费、无月费。"
                    )
                    appendLine()
                    withLink(LinkAnnotation.Url("https://go.apimart.ai/gh-rikkahub")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("通过此注册链接注册即可开用")
                        }
                    }
                }
            )
        }
        SILICON_FLOW_PROVIDER_ID -> {
            MarkdownBlock(
                content = """
                    ${stringResource(R.string.silicon_flow_description)}
                    ${stringResource(R.string.silicon_flow_website)}
                """.trimIndent()
            )
        }
        AI_302_PROVIDER_ID -> {
            Text(
                text = buildAnnotatedString {
                    append("企业级AI服务, 官网：")
                    withLink(LinkAnnotation.Url("https://302.ai/")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("https://302.ai/")
                        }
                    }
                }
            )
        }
        MARU_CODE_PROVIDER_ID -> {
            Text(
                text = buildAnnotatedString {
                    append(
                        "MaruCode 是一家偶尔做做慈善的小破站 API，自营号池，主要提供 Codex、Claude Code、GPT Image 等主流模型，支持 Websocket 协议，明码标价(Codex 0.25x, CC 1.5x)，透明汇率(1:1)。"
                    )
                    appendLine()
                    withLink(LinkAnnotation.Url("https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("新用户注册送 2 刀")
                        }
                    }
                    appendLine()
                    withLink(LinkAnnotation.Url("https://images-2.muteki.site")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("生图工作台🖼️")
                        }
                    }
                }
            )
        }
        STA1N_PROVIDER_ID -> {
            Text(
                text = buildAnnotatedString {
                    append("主要为 RP 玩家服务的站点")
                    appendLine()
                    append("官网：")
                    withLink(LinkAnnotation.Url("https://sta1n.ai")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("https://sta1n.ai")
                        }
                    }
                }
            )
        }
        WEN_PROVIDER_ID -> {
            Text(
                text = buildAnnotatedString {
                    append("主打 DeepSeek 系列（v3.2 满血版；v4pro、4.1、1017 全天谷价），为角色扮演与长剧情打造")
                    appendLine()
                    append("官网：")
                    withLink(LinkAnnotation.Url("https://wen.ygxnhzy.cn")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("https://wen.ygxnhzy.cn")
                        }
                    }
                }
            )
        }
        NA_API_PROVIDER_ID -> {
            Text(
                text = buildAnnotatedString {
                    append("钠API（naapi.cc）是 OpenAI 兼容的 LLM 网关，以优惠价格提供 OpenAI、Anthropic、Google 等 300+ 模型访问")
                    appendLine()
                    append("官网：")
                    withLink(LinkAnnotation.Url("https://naapi.cc/register?aff=rikkahub")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("https://naapi.cc")
                        }
                    }
                    appendLine()
                    append("充值：")
                    withLink(LinkAnnotation.Url("https://naapi.cc/console/topup")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("https://naapi.cc/console/topup")
                        }
                    }
                }
            )
        }
        SEAN_AI_PROVIDER_ID -> {
            Text(
                text = buildAnnotatedString {
                    append("免注册打开直接试聊！支持 Gemini、DeepSeek、Claude、入梦等主力模型，包月不限次数畅聊，注册签到还送免费额度。")
                    appendLine()
                    withLink(LinkAnnotation.Url("https://go.toter.me/buy?from=rikkahub")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("开通包月无限卡")
                        }
                    }
                    appendLine()
                    withLink(LinkAnnotation.Url("https://go.toter.me/rikkahub?from=rikkahub")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("官网 / 免费领额度")
                        }
                    }
                }
            )
        }
    }
}
