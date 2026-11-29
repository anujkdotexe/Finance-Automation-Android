package com.financeautomation.presentation.screens

/**
 * The one number of things waiting for review, shown by the Needs Review header, its badge and the Dashboard.
 * [inboxCount] and [dashboardCount] count the same entries and may load at different moments; due subscriptions
 * are counted by neither.
 */
internal fun reviewTotal(inboxCount: Int, dashboardCount: Int, subscriptionsDue: Int): Int =
    maxOf(inboxCount, dashboardCount) + subscriptionsDue
