package dev.mishakov.pockethub.mediapc

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.wallet.ProtectWalletWindow
import dev.mishakov.pockethub.mediapc.MediaPcProtocol.text
import dev.mishakov.pockethub.mediapc.MediaPcProtocol.requireKeys
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class MediaPcPairing(private val transport:MediaPcTransport,private val now:()->Long=SystemClock::elapsedRealtime) {
    private fun response(j:org.json.JSONObject,code:MediaPcProtocol.PairCode):Pair<String,String> {
        j.requireKeys(setOf("status","pcId","pcName"))
        require(j.text("pcId",36)==code.pcId)
        val status=j.text("status",16);require(status in setOf("pending","accepted","denied","expired"))
        val name=MediaPcProtocol.label(j.text("pcName",64),64).ifEmpty { "ПК" }
        return status to name
    }
    suspend fun pair(code:MediaPcProtocol.PairCode,onPending:suspend ()->Unit):MediaPcPeer {
        val id=UUID.randomUUID().toString()
        val credential=MediaPcProtocol.secret()
        val first=withContext(Dispatchers.IO) {response(transport.start(code,id,Build.MODEL,credential,now()+2500),code)}
        require(first.first in setOf("pending","accepted"))
        val peer=MediaPcPeer(code.pcId,first.second,code.host,code.pin,id,credential)
        if(first.first=="accepted") return peer
        onPending()
        val deadline=now()+120_000L
        while(now()<deadline) {
            delay(1200)
            val result=withContext(Dispatchers.IO) {response(transport.get(peer,"/pair/status",minOf(deadline,now()+2500)),code)}
            when(result.first) {
                "accepted"->return MediaPcPeer(code.pcId,result.second,code.host,code.pin,id,credential)
                "denied","expired"->error("pair rejected")
            }
        }
        error("pair expired")
    }
}

@Composable
internal fun MediaPcSettings() {
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val store=remember(context){MediaPcStore(context)}
    val scope=rememberCoroutineScope()
    var config by remember {mutableStateOf<MediaPcConfig?>(null)}
    var ready by remember {mutableStateOf(false)}
    var status by remember {mutableStateOf("")}
    var operation by remember {mutableStateOf<Job?>(null)}
    var input by remember {mutableStateOf("")}
    var pairDialog by remember {mutableStateOf(false)}
    var camera by remember {mutableStateOf(false)}
    var watchDialog by remember {mutableStateOf<List<Pair<String,String>>?>(null)}
    var forget by remember {mutableStateOf<MediaPcPeer?>(null)}
    val busy=operation?.isActive==true
    ProtectWalletWindow(pairDialog||camera||busy)
    fun refresh() { scope.launch {
        config=withContext(Dispatchers.IO){runCatching {store.read()}.getOrNull()}
        ready=true
    } }
    LaunchedEffect(Unit) { refresh() }
    DisposableEffect(owner) {
        val observer=LifecycleEventObserver { _,event->
            if(event==Lifecycle.Event.ON_STOP) {
                operation?.cancel();operation=null;input="";pairDialog=false;camera=false;watchDialog=null
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {owner.lifecycle.removeObserver(observer);operation?.cancel();input=""}
    }
    fun run(action:suspend ()->Unit) {
        if(operation?.isActive==true)return
        status=""
        operation=scope.launch {
            try { action() }
            catch(c:CancellationException){throw c}
            catch(_:Exception){status="Не удалось выполнить запрос. Проверьте соединение и настройки."}
            finally{operation=null}
        }
    }
    suspend fun change(f:(MediaPcConfig)->MediaPcConfig) {
        val updated=withContext(Dispatchers.IO){store.update(f)}
        config=updated
        if(!withContext(Dispatchers.IO){MediaPcCapability.announce(context,updated)}) {
            status="Не удалось сообщить часам об изменении. Проверьте связь с часами."
        }
    }
    fun pair(raw:String) {
        val code=runCatching {MediaPcProtocol.parseQr(raw.trim())}.getOrNull()
        if(code==null){status="Это не QR-код подключения AppShelf.";return}
        camera=false;pairDialog=false;input=""
        run {
            val c=requireNotNull(config)
            require(c.pcs.size<MediaPcProtocol.MAX_PCS||c.pcs.any {it.pcId==code.pcId})
            val peer=MediaPcPairing(PinnedMediaPcTransport()).pair(code){status="Подтвердите подключение на ПК. Ожидаем ответа…"}
            currentCoroutineContext().ensureActive()
            change { latest-> MediaPcConfig(latest.enabled,latest.watchId,latest.pcs.filterNot{it.pcId==peer.pcId}+peer,latest.watchLabel) }
            status="ПК подключён. Выберите часы и включите управление."
        }
    }
    val cameraPermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {granted->
        if(granted)camera=true else status="Для сканирования QR-кода разрешите камеру или вставьте код вручную."
    }
    HubCard(Modifier.fillMaxWidth().padding(horizontal=HubSpacing.page).testTag("media-pc-settings")) {
        Column(Modifier.padding(HubSpacing.card),verticalArrangement=Arrangement.spacedBy(HubSpacing.gap)) {
            Text("Медиа ПК",style=MaterialTheme.typography.titleMedium)
            Text("Управляйте текущим проигрывателем Windows с выбранных часов. PocketHub передаёт только короткие команды выбранному ПК.")
            val c=config
            if(!ready) CircularProgressIndicator(Modifier.size(24.dp))
            else if(c==null)Text("Не удалось открыть сохранённые подключения. Управление недоступно.",color=MaterialTheme.colorScheme.error)
            else {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Разрешить управление с часов")
                        Text(if(c.watchId.isBlank())"Сначала выберите часы" else if(c.enabled)"Включено" else "Выключено",
                            style=MaterialTheme.typography.bodySmall)
                    }
                    Switch(c.enabled,{value->run{change {latest->MediaPcConfig(value,latest.watchId,latest.pcs,latest.watchLabel)}}},
                        enabled=!busy&&c.watchId.isNotBlank()&&c.pcs.isNotEmpty(),modifier=Modifier.testTag("media-pc-enabled"))
                }
                if(c.watchLabel.isNotEmpty()) Text("Часы: ${c.watchLabel}",style=MaterialTheme.typography.bodySmall)
                TextButton(onClick={run {
                    val nodes=withContext(Dispatchers.IO){Tasks.await(Wearable.getNodeClient(context).connectedNodes,3,TimeUnit.SECONDS)}
                        .filter {it.isNearby&&it.id.isNotBlank()&&it.id.length<=128}
                        .map {it.id to MediaPcProtocol.label(it.displayName,64).ifEmpty {"Часы"}}
                    if(nodes.isEmpty())status="Не удалось найти часы рядом." else watchDialog=nodes
                }},enabled=!busy,modifier=Modifier.testTag("media-pc-select-watch")){Text(if(c.watchId.isBlank())"Выбрать часы" else "Сменить часы")}
                if(c.pcs.isEmpty())Text("Нет подключённых ПК.")
                else c.pcs.forEach {pc->
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)){Text(pc.pcName);Text("Подключён",style=MaterialTheme.typography.bodySmall)}
                        TextButton({forget=pc},enabled=!busy){Text("Забыть")}
                    }
                }
                TextButton({pairDialog=true},enabled=!busy&&c.pcs.size<MediaPcProtocol.MAX_PCS,modifier=Modifier.testTag("media-pc-add")){Text("Подключить ПК")}
            }
            if(status.isNotEmpty())Text(status,modifier=Modifier.testTag("media-pc-status"))
            if(busy)TextButton({operation?.cancel();operation=null;status="Отменено"}){Text("Отмена")}
            Text("Сервисы Google могут передавать запросы между сопряжёнными устройствами через интернет. Данные доступа к ПК остаются только на телефоне. Чтобы отозвать доступ полностью, удалите подключение также в AppShelf.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    watchDialog?.let {nodes->
        AlertDialog(onDismissRequest={watchDialog=null},title={Text("Выберите часы")},text={
            Column {nodes.forEach {(id,name)->TextButton({watchDialog=null;run {
                change{latest->MediaPcConfig(false,id,latest.pcs,name)}
                status="Часы выбраны. Включите управление."
            }}){Text(name)}}}
        },confirmButton={},dismissButton={TextButton({watchDialog=null}){Text("Отмена")}})
    }
    forget?.let {pc->
        AlertDialog(onDismissRequest={forget=null},title={Text("Забыть ПК?")},text={Text("Телефон больше не сможет управлять ${pc.pcName}. Отзовите доверие также в AppShelf.")},
          confirmButton={TextButton({forget=null;run {change {latest->
              val rest=latest.pcs.filterNot{it.pcId==pc.pcId};MediaPcConfig(latest.enabled&&rest.isNotEmpty(),latest.watchId,rest,latest.watchLabel)
          }}}){Text("Забыть")}},dismissButton={TextButton({forget=null}){Text("Отмена")}})
    }
    if(pairDialog)AlertDialog(onDismissRequest={pairDialog=false;input=""},title={Text("Подключить ПК")},text={
        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("В AppShelf откройте управление медиа с часов, затем покажите QR-код и подтвердите подключение на ПК.")
            TextButton({
                if(ContextCompat.checkSelfPermission(context,Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)camera=true
                else cameraPermission.launch(Manifest.permission.CAMERA)
            }){Text("Сканировать QR-код")}
            if(status.isNotEmpty()) Text(status, color=MaterialTheme.colorScheme.error)
            OutlinedTextField(value=input,onValueChange={if(it.length<=500)input=it},label={Text("Код подключения")},
                visualTransformation=PasswordVisualTransformation(),singleLine=true,modifier=Modifier.testTag("media-pc-pair-code"))
        }
    },confirmButton={TextButton({pair(input)},enabled=input.isNotBlank()){Text("Подключить")}},
        dismissButton={TextButton({pairDialog=false;input=""}){Text("Отмена")}})
    if(camera)AlertDialog(onDismissRequest={camera=false},title={Text("QR-код AppShelf")},text={
        PairQrCamera(Modifier.fillMaxWidth().height(240.dp),{raw->pair(raw)},{camera=false;status="Камера недоступна или QR-код не подходит."})
    },confirmButton={TextButton({camera=false}){Text("Закрыть")}})
}
