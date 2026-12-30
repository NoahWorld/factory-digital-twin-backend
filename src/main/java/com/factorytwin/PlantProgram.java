package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import static com.factorytwin.PlantRunSpec.identifier;

/** Closed instruction vocabulary. Preorder indexes preserve order in JSONB comparisons. */
final class PlantProgram {
  static final String KEY = "BehaviorProgram";
  static final Set<String> PARAMETERS = Set.of("Number","Interval","ProcTime","SetupTime","Capacity","Speed","Length");
  private static final Set<String> LOCAL = Set.of("local","pause","stop");
  private static final Set<String> BRANCH = Set.of("sequence","selector","parallel","race");
  private static final Set<String> SINGLE = Set.of("root","guard","repeat","retry","timeout","invert","alwaysSuccess","subtree");
  private static final Set<String> TEST = Set.of("condition","guard");
  private static void number(JsonNode n) {
    Json.require(n.isNumber() && Double.isFinite(n.doubleValue()) && Math.abs(n.doubleValue())<=1e12,"行为树数值超出范围。");
  }
  static boolean remote(String kind) {return !LOCAL.contains(kind);}
  static void check(JsonNode program) {
    Json.fields(program,"frameId","objectId","key","treeId","value","steps","slots");
    identifier(program,"treeId");
    Json.require("tree".equals(identifier(program,"objectId")),"行为树标识无效。");
    Json.integer(program,"value",1,1);
    var steps=program.path("steps");
    var slots=program.path("slots");
    Json.require(steps.isArray() && steps.size()>=2 && steps.size()<=512 &&
      slots.isArray() && slots.size()<=256,"行为树展开后最多 512 节点、256 变量。");
    int i=0;
    for(var s:slots) {
      Json.integer(s,"index",i,i); i++;
      String k=identifier(s,"kind");
      if(remote(k)){
        Json.require(PARAMETERS.contains(k)||k.equals("count"),"变量类型无效。");
        Json.fields(s,"kind","index","value","frameId","objectId");
        identifier(s,"frameId");identifier(s,"objectId");
      }else Json.fields(s,"kind","index","value");
      number(s.path("value"));
    }
    int[] children=new int[steps.size()];
    var ancestors=new ArrayDeque<Integer>();
    i=0;
    for(var step:steps) {
      Json.integer(step,"index",i,i);
      String kind=identifier(step,"kind");
      int parent=(int)Json.integer(step,"parent",i==0?-1:0,i-1);
      while(!ancestors.isEmpty() && ancestors.peek()!=parent)ancestors.pop();
      Json.require((i==0 || !ancestors.isEmpty()) && ancestors.size()<128 &&
         (i==0)==kind.equals("root"),"行为树父节点顺序或深度无效。");
      if(i>0)children[parent]++;
      ancestors.push(i++);
      if(TEST.contains(kind)||Set.of("device","set","add").contains(kind)){
        Json.require(!slots.isEmpty(),"变量不存在。");
        var slot=slots.get((int)Json.integer(step,"slot",0,slots.size()-1));
        if(!kind.equals("device"))number(step.path("value"));
        if(TEST.contains(kind)){
          Json.fields(step,"index","parent","kind","slot","op","value","until");
          Json.require(Set.of("==","!=","<","<=",">",">=").contains(identifier(step,"op")),"比较符无效。");
          if(step.has("until"))Json.require(step.get("until").isBoolean() &&
            (!step.get("until").booleanValue()||"count".equals(slot.path("kind").asText())),"等待条件需要出口计数。");
        }else if(kind.equals("device"))Json.fields(step,"index","parent","kind","slot");
        else{
          Json.fields(step,"index","parent","kind","slot","value");
          Json.require(!"count".equals(slot.path("kind").asText()),"出口计数只读。");
        }
      }else if(Set.of("feedOne","waitExit").contains(kind)){
        Json.fields(step,"index","parent","kind","frameId","objectId");
        identifier(step,"frameId");identifier(step,"objectId");
      }else if(Set.of("repeat","retry","wait","timeout").contains(kind)){
        Json.fields(step,"index","parent","kind","value");
        if(kind.equals("repeat")||kind.equals("retry")) Json.integer(step,"value",1,10000);
        else {
          var value=step.path("value"); number(value);
          Json.require(value.doubleValue()>=0 && value.doubleValue()<=86400 && (!kind.equals("timeout")||value.doubleValue()>0),"等待时间无效。");
        }
      }else if("log".equals(kind)){
        Json.fields(step,"index","parent","kind","message");
        Json.require(step.path("message").isTextual() && step.get("message").textValue().length()<=1024,"日志无效。");
      }else{
        Json.fields(step,"index","parent","kind");
        Json.require(SINGLE.contains(kind)||BRANCH.contains(kind)||Set.of("success","failure","pause","stop").contains(kind),"不支持的行为树指令。");
      }
    }
    for(i=0;i<children.length;i++){
      String k=steps.get(i).get("kind").textValue();
      Json.require(BRANCH.contains(k)?children[i]>0:children[i]==(SINGLE.contains(k)?1:0),"行为树子节点数量无效。");
    }
  }
}
