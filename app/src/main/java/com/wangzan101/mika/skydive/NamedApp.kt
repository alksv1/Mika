package com.wangzan101.mika.skydive

/**
 * 话里点了哪个 App:[apps] 是(包名, 名字),名字出现在 [text] 里(不分大小写)的取最长的那个,
 * 「微信读书」「微信」都出现时算微信读书;名字短于两个字的不算(太容易误中)。没有为 null。
 */
internal fun namedApp(text: String, apps: List<Pair<String, String>>): String? =
    apps.filter { (_, label) -> label.trim().length >= 2 && text.contains(label.trim(), ignoreCase = true) }
        .maxByOrNull { it.second.trim().length }?.first
