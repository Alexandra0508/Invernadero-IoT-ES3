#include <Arduino.h>
#include <BluetoothSerial.h>
#include <ArduinoJson.h>
#include <Preferences.h>
#include <DHT.h>
#include <esp_system.h>

#if !defined(CONFIG_BT_SPP_ENABLED)
#error Este firmware requiere un ESP32 con Bluetooth clasico SPP.
#endif

constexpr int PIN_DHT=15, PIN_LDR=34, RELE_VENTILADOR=25, RELE_LUZ=26, VENT_IN_NEG=27;
// Cambiar a LOW si el modulo fisico se activa con nivel bajo.
constexpr int RELE_ACTIVO=HIGH;
constexpr size_t MAX_TRAMA=512;
constexpr unsigned long INTERVALO=3000, TIMEOUT=15000;
DHT dht(PIN_DHT,DHT11);
BluetoothSerial BT;
Preferences prefs;
String clave, trama, usb;
bool descartar=false, descartarUsb=false, autorizado=false, conectado=false;
bool automatico=true, vent=false, luz=false, sensorValido=false;
float temp=0, hum=0, umbral=28;
int ldr=0;
unsigned long ultimaMedicion=0, ultimaActividad=0;

// Cola FIFO persistente NVS: una clave por muestra; RAM es solo el indice/cache.
// Se conserva el identificador original incluso tras reiniciar el ESP32.
struct Muestra {
  uint64_t orden;
  uint32_t origen, seq;
  float t,h;
  int32_t l;
  uint32_t uptime;
};
constexpr int CAP=60;
constexpr uint32_t MAGIC=0x494F5431;
struct Registro { uint32_t magic; Muestra muestra; };
struct Pendiente { Muestra muestra; int slot; };
Preferences historial;
Pendiente cola[CAP]; bool ocupado[CAP]={};
int cabeza=0, cantidad=0; uint32_t secuencia=0, bootId=0;
uint64_t siguienteOrden=0;
bool flashLista=false;
unsigned long ultimoEnvio=0, descartadas=0;
void claveSlot(int slot,char *key,size_t n){snprintf(key,n,"m%02d",slot);}
void idMuestra(const Muestra &m,char *id,size_t n){snprintf(id,n,"%08lx-%08lx",(unsigned long)m.origen,(unsigned long)m.seq);}
bool muestraValida(const Muestra &m){
  return m.orden>0 && m.seq>0 && isfinite(m.t) && isfinite(m.h) && m.t>=-40 && m.t<=80 && m.h>=0 && m.h<=100 && m.l>=0 && m.l<=4095;
}
void recuperarCola(){
  flashLista=historial.begin("historial_v1",false);
  if(!flashLista){Serial.println("NVS historial no disponible");return;}
  for(int i=0;i<CAP;i++){
    char key[8];claveSlot(i,key,sizeof(key));
    if(!historial.isKey(key))continue;
    ocupado[i]=true; Registro r{};
    if(historial.getBytesLength(key)!=sizeof(r) || historial.getBytes(key,&r,sizeof(r))!=sizeof(r) || r.magic!=MAGIC || !muestraValida(r.muestra)){
      // No sobrescribir datos ilegibles automaticamente.
      Serial.printf("NVS registro ilegible, slot %d reservado\n",i);continue;
    }
    cola[cantidad++]={r.muestra,i};
    if(r.muestra.orden>siguienteOrden)siguienteOrden=r.muestra.orden;
  }
  // Orden de insercion, independiente de la ubicacion fisica o del reinicio.
  for(int i=1;i<cantidad;i++){
    Pendiente p=cola[i];int j=i;
    while(j>0 && cola[j-1].muestra.orden>p.muestra.orden){cola[j]=cola[j-1];j--;}
    cola[j]=p;
  }
  Serial.printf("NVS historial recuperado: %d/%d\n",cantidad,CAP);
}
void guardarMuestra(){
  if(!sensorValido)return;
  if(!flashLista || cantidad==CAP){descartadas++;return;}
  int slot=0;while(slot<CAP && ocupado[slot])slot++;
  if(slot==CAP){descartadas++;return;}
  Registro r{};r.magic=MAGIC;
  r.muestra={siguienteOrden+1,bootId,++secuencia,temp,hum,ldr,(uint32_t)millis()};
  char key[8];claveSlot(slot,key,sizeof(key));
  // No anunciar una muestra hasta que NVS confirme su escritura.
  if(historial.putBytes(key,&r,sizeof(r))!=sizeof(r)){
    descartadas++;
    // Si quedo un registro tras un fallo, no reutilizarlo hasta reiniciar.
    if(historial.isKey(key))ocupado[slot]=true;
    Serial.println("Error guardando muestra en NVS");return;
  }
  siguienteOrden=r.muestra.orden;ocupado[slot]=true;
  cola[(cabeza+cantidad)%CAP]={r.muestra,slot};cantidad++;
}
void confirmarPendiente(const char *recibido){
  if(!cantidad || !flashLista)return;
  const Pendiente &p=cola[cabeza];char id[32];idMuestra(p.muestra,id,sizeof(id));
  if(strcmp(id,recibido))return;
  char key[8];claveSlot(p.slot,key,sizeof(key));
  // Solo borrar tras ACK de la app (que confirma su guardado local).
  if(!historial.remove(key)){Serial.println("Error borrando muestra NVS; se reintentara");return;}
  ocupado[p.slot]=false;cabeza=(cabeza+1)%CAP;cantidad--;
}
void enviarPendiente(){
  if(!autorizado||!cantidad||millis()-ultimoEnvio<1000)return;
  ultimoEnvio=millis();const Muestra &m=cola[cabeza].muestra;char id[32];idMuestra(m,id,sizeof(id));
  JsonDocument d;d["type"]="HISTORY";d["id"]=id;d["temp"]=m.t;d["hum"]=m.h;d["ldr"]=m.l;d["uptime"]=m.uptime;d["dropped"]=descartadas;
  if(BT.hasClient()){serializeJson(d,BT);BT.write('\n');}
}
void salidas(){
  digitalWrite(VENT_IN_NEG,LOW);
  digitalWrite(RELE_VENTILADOR,vent?HIGH:LOW);
  digitalWrite(RELE_LUZ,luz?RELE_ACTIVO:!RELE_ACTIVO);
}
void controlAuto(){
  if(!automatico) return;
  // Ante fallo DHT se mantiene ventilacion encendida como contingencia del prototipo.
  vent=!sensorValido || temp>umbral || hum>75;
  luz=ldr>2000;
  salidas();
}
void volverAuto(){automatico=true; controlAuto();}
void enviar(JsonDocument &d){if(BT.hasClient()){serializeJson(d,BT);BT.write('\n');}}
void error(const char *codigo,const char *cmd=""){
  JsonDocument d; d["type"]="ERR";d["code"]=codigo;d["cmd"]=cmd;enviar(d);
}
void estado(JsonDocument &d){
  d["mode"]=automatico?"AUTO":"MANUAL";d["vent"]=vent;d["light"]=luz;d["threshold"]=umbral;
}
void ack(const char *cmd){JsonDocument d;d["type"]="ACK";d["cmd"]=cmd;estado(d);enviar(d);}
void telemetria(){
  if(!autorizado)return;
  JsonDocument d;d["type"]="DATA";d["sensor_ok"]=sensorValido;
  if(sensorValido){d["temp"]=temp;d["hum"]=hum;}else{d["temp"]=nullptr;d["hum"]=nullptr;}
  d["ldr"]=ldr;estado(d);enviar(d);
}
void medir(){
  float t=dht.readTemperature(), h=dht.readHumidity();
  sensorValido=isfinite(t)&&isfinite(h)&&t>=-40&&t<=80&&h>=0&&h<=100;
  if(sensorValido){temp=t;hum=h;}
  ldr=analogRead(PIN_LDR);controlAuto();guardarMuestra();telemetria();
  Serial.printf("DHT ok=%d temp=%.1f hum=%.1f LDR=%d vent=%d luz=%d\n", sensorValido,temp,hum,ldr,vent,luz);
}
void procesar(const String &s){
  JsonDocument d;
  if(deserializeJson(d,s)||!d.is<JsonObject>()||!d["cmd"].is<const char*>()||!d["type"].is<const char*>()||strcmp(d["type"].as<const char*>(),"CMD")){error("BAD_FRAME");return;}
  const char *cmd=d["cmd"].as<const char*>();
  if(!strcmp(cmd,"AUTH")){
    autorizado=clave.length()>=12 && d["token"].is<const char*>() && clave==d["token"].as<const char*>();
    if(!autorizado){volverAuto();error("UNAUTHORIZED",cmd);return;}
    ultimaActividad=millis();ack(cmd);telemetria();return;
  }
  if(!autorizado){error("UNAUTHORIZED",cmd);return;}
  ultimaActividad=millis();
  if(!strcmp(cmd,"HISTORY_ACK")){
    if(d["id"].is<const char*>())confirmarPendiente(d["id"].as<const char*>());
    return;
  }
  if(!strcmp(cmd,"PING")){ack(cmd);return;}
  if(!strcmp(cmd,"GET_DATA")){ack(cmd);telemetria();return;}
  if(!strcmp(cmd,"MODE")){
    const char *v=d["value"]|"";
    if(!strcmp(v,"AUTO"))volverAuto();else if(!strcmp(v,"MANUAL"))automatico=false;else{error("BAD_VALUE",cmd);return;}
  }else if(!strcmp(cmd,"VENT")||!strcmp(cmd,"LUZ")){
    if(automatico){error("AUTO_MODE",cmd);return;}
    if(!d["value"].is<int>()){error("BAD_VALUE",cmd);return;}
    int v=d["value"].as<int>();if(v!=0&&v!=1){error("OUT_OF_RANGE",cmd);return;}
    if(!strcmp(cmd,"VENT"))vent=v;else luz=v;salidas();
  }else if(!strcmp(cmd,"SET_UMBRAL")){
    if(!d["value"].is<int>()){error("BAD_VALUE",cmd);return;}
    int v=d["value"].as<int>();if(v<10||v>50){error("OUT_OF_RANGE",cmd);return;}
    umbral=v;controlAuto();
  }else{error("UNKNOWN_CMD",cmd);return;}
  ack(cmd);telemetria();
}
// Provisionamiento exclusivamente por USB. Nunca imprime la clave.
void configurarUSB(const String &s){
  if(!s.startsWith("SET_TOKEN ")){Serial.println("Use SET_TOKEN seguido de una clave propia de 12 a 64 caracteres.");return;}
  String v=s.substring(10);
  if(v.length()<12||v.length()>64){Serial.println("Longitud invalida");return;}
  if(prefs.putString("token",v)==0){Serial.println("Error de almacenamiento");return;}
  clave=v;autorizado=false;volverAuto();Serial.println("Clave configurada. Autentique nuevamente.");
}
void setup(){
  Serial.begin(115200);bootId=esp_random();dht.begin();analogReadResolution(12);
  digitalWrite(RELE_VENTILADOR,!RELE_ACTIVO);digitalWrite(RELE_LUZ,!RELE_ACTIVO);
  digitalWrite(VENT_IN_NEG,LOW);pinMode(VENT_IN_NEG,OUTPUT);
  pinMode(RELE_VENTILADOR,OUTPUT);pinMode(RELE_LUZ,OUTPUT);salidas();
  prefs.begin("invernadero",false);clave=prefs.getString("token","");
  recuperarCola();
  BT.enableSSP(false, false); // Emparejamiento Bluetooth; verificar proteccion del enlace en hardware.
  if(!BT.begin("Invernadero-ESP32"))Serial.println("Error iniciando Bluetooth");
  Serial.println(clave.length()>=12?"Clave configurada":"Configure clave por USB antes de conectar");
  medir();ultimaMedicion=millis();
}
void loop(){
  bool actual=BT.hasClient();
  if(actual!=conectado){conectado=actual;autorizado=false;trama="";descartar=false;volverAuto();}
  if(autorizado&&millis()-ultimaActividad>TIMEOUT){autorizado=false;volverAuto();error("SESSION_TIMEOUT");}
  // Limitar bytes por iteracion evita que una rafaga impida leer sensores.
  for(int i=0;i<128&&BT.available();i++){
    char c=BT.read();
    if(c=='\n'){if(descartar)error("FRAME_TOO_LONG");else if(trama.length())procesar(trama);trama="";descartar=false;}
    else if(c!='\r'&&!descartar){if(trama.length()>=MAX_TRAMA){trama="";descartar=true;}else trama+=c;}
  }
  for(int i=0;i<128&&Serial.available();i++){
    char c=Serial.read();
    if(c=='\n'){if(!descartarUsb&&usb.length())configurarUSB(usb);usb="";descartarUsb=false;}
    else if(c!='\r'&&!descartarUsb){if(usb.length()>=100){usb="";descartarUsb=true;}else usb+=c;}
  }
  if(millis()-ultimaMedicion>=INTERVALO){ultimaMedicion=millis();medir();}
  enviarPendiente();
  delay(2);
}
