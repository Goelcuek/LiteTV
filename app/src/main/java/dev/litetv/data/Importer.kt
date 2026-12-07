package dev.litetv.data

import org.json.JSONObject
import org.schabi.newpipe.extractor.ServiceList
import java.io.ByteArrayInputStream

/**
 * Imports subscriptions from:
 *  - Google Takeout: subscriptions.csv, or the whole Takeout .zip
 *  - NewPipe: "Export subscriptions" .json
 *  - YouTube Data API style JSON array
 */
object Importer {
    /** Returns the number of newly added channels. Blocking; call off the main thread. */
    fun import(bytes: ByteArray): Int {
        val channels = parse(bytes)
        if (channels.isEmpty()) error("No channels found in that file")
        return Store.addSubscriptions(channels)
    }

    fun parse(bytes: ByteArray): List<Card> {
        val ex = ServiceList.YouTube.subscriptionExtractor
        val text = runCatching { String(bytes, Charsets.UTF_8).trimStart('﻿', ' ', '\n', '\r', '\t') }.getOrDefault("")
        val items: List<Pair<String, String>> = when {
            bytes.size > 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() ->
                ex.fromInputStream(ByteArrayInputStream(bytes), "zip").map { it.url() to it.name() }
            text.startsWith("{") -> {
                // NewPipe export: {"subscriptions":[{"service_id":0,"url":"…","name":"…"}]}
                val arr = JSONObject(text).optJSONArray("subscriptions") ?: error("Unknown JSON format")
                (0 until arr.length()).map { arr.getJSONObject(it) }
                    .filter { it.optInt("service_id", 0) == 0 }
                    .map { it.optString("url") to it.optString("name") }
            }
            text.startsWith("[") ->
                ex.fromInputStream(ByteArrayInputStream(bytes), "json").map { it.url() to it.name() }
            else ->
                ex.fromInputStream(ByteArrayInputStream(bytes), "csv").map { it.url() to it.name() }
        }
        return items.filter { it.first.isNotBlank() }.map { (url, name) ->
            Card(Card.CHANNEL, url, name, subtitle = "Channel", channelUrl = url, channelName = name)
        }
    }
}
