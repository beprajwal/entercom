package com.beprajwal.entercom.notification

import com.beprajwal.entercom.locked.SessionRef
import kotlinx.coroutines.*

/** Main-owner presentation only. Audio/message effects never wait for this half-second display lane. */
class NotificationPublisher<T>(private val scope:CoroutineScope,private val monotonicMillis:()->Long,
    private val publish:(T)->Unit,private val intervalMillis:Long=500):AutoCloseable {
    private var session:SessionRef?=null
    private var highestGeneration=Long.MIN_VALUE
    private var revision=0L
    private var lastPosted:Long?=null
    private var latest:T?=null
    private var pending:Job?=null
    private var epoch=0L
    private var closed=false
    init{require(intervalMillis>0)}
    fun start(session:SessionRef,value:T){
        if(closed||session.generation<=highestGeneration)return
        stop();highestGeneration=session.generation;this.session=session;revision=0
        send(value)
    }
    fun update(session:SessionRef,revision:Long,value:T){
        if(closed||this.session!=session||revision<=this.revision)return
        this.revision=revision;latest=value
        val wait=(intervalMillis-(monotonicMillis()-(lastPosted?:Long.MIN_VALUE))).coerceAtLeast(0)
        if(wait==0L){pending?.cancel();pending=null;latest=null;send(value);return}
        if(pending!=null)return
        val current=epoch
        val job=scope.launch(start=CoroutineStart.LAZY){
            delay(wait)
            if(closed||epoch!=current||this@NotificationPublisher.session!=session)return@launch
            pending=null
            val next=latest?:return@launch
            latest=null;send(next)
        }
        pending=job;job.start()
    }
    private fun send(value:T){lastPosted=monotonicMillis();publish(value)}
    fun stop(){epoch++;pending?.cancel();pending=null;latest=null;session=null;lastPosted=null}
    override fun close(){if(closed)return;closed=true;stop()}
}
