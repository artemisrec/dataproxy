package com.dataproxy.network

/**
 * A copy of a set that other threads change while it is taken, such as
 * ConcurrentHashMap.newKeySet().
 *
 * Not Kotlin's toList(): that reads the size first and, for one element, takes
 * the first without looking again, so an element removed in between throws
 * NoSuchElementException. That could crash a proxy stop.
 */
internal fun <T> Set<T>.snapshot(): List<T> = ArrayList(this)
