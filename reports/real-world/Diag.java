import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import java.nio.file.Path;
import java.util.*;
public class Diag {
  record Task(long tid,String thread,long jfrStart,long jfrEnd,long startMs,long durNs,String req,String ep,String kind){ }
  public static void main(String[] a) throws Exception {
    Map<Long,List<Task>> byThread=new HashMap<>();
    List<RecordedEvent> sleeps=new ArrayList<>();
    int tasks=0;
    try(RecordingFile rf=new RecordingFile(Path.of(a[0]))){
      while(rf.hasMoreEvents()){
        RecordedEvent e=rf.readEvent(); String n=e.getEventType().getName();
        if(n.equals("dev.commonpooldoctor.CpDTaskExec")){
          tasks++;
          long tid=e.getThread()==null?-1:e.getThread().getJavaThreadId();
          long js=e.getStartTime().toEpochMilli();
          long je=js+e.getDuration().toMillis();
          long sms=-1,dur=-1; String req=null,ep=null;
          try{sms=e.getLong("startEpochMillis");}catch(Throwable t){}
          try{dur=e.getLong("durationNanos");}catch(Throwable t){}
          try{req=e.getString("requestId");}catch(Throwable t){}
          try{ep=e.getString("endpoint");}catch(Throwable t){}
          byThread.computeIfAbsent(tid,k->new ArrayList<>()).add(new Task(tid,jt(e),js,je,sms,dur,req,ep,""));
        } else if(n.equals("jdk.ThreadSleep")) sleeps.add(e);
      }
    }
    int total=0,overlapFile=0,startIn=0,startInWall=0,noTaskThread=0,taskStartsAfterBlock=0;
    long maxStartLag=Long.MIN_VALUE,maxEndOver=Long.MIN_VALUE;
    Map<String,Integer> cats=new TreeMap<>();
    for(RecordedEvent e:sleeps){
      String th=jt(e); if(th==null||!th.startsWith("ForkJoinPool")) continue;
      if(e.getDuration().toMillis()<10) continue;
      total++;
      long bs=e.getStartTime().toEpochMilli(), be=bs+e.getDuration().toMillis();
      long tid=e.getThread().getJavaThreadId();
      List<Task> ts=byThread.getOrDefault(tid,List.of());
      boolean found=false,overlaps=false;
      long bestLag=Long.MAX_VALUE,bestOver=Long.MIN_VALUE;
      for(Task t:ts){
        long lag=bs-t.startMs; // startMs wall
        if(lag>=0 && lag<bestLag){bestLag=lag;bestOver=be-(t.startMs+(t.durNs>=0?t.durNs/1000000:0));found=true;}
        if(bs>=t.jfrStart-10 && bs<=t.jfrEnd+10) overlaps=true;
      }
      if(ts.isEmpty()){noTaskThread++;cats.merge("no-tasks-on-thread",1,Integer::sum);continue;}
      if(!found){cats.merge("all-tasks-start-after-block(wall)",1,Integer::sum);continue;}
      if(bestLag>maxStartLag)maxStartLag=bestLag; if(bestOver>maxEndOver)maxEndOver=bestOver;
      if(bestLag>=0) startIn++;
      if(overlaps) overlapFile++;
      cats.merge("startInsideWall_lagMs="+Math.min(200,bestLag),1,Integer::sum);
    }
    System.out.println("tasks="+tasks+" sleepsWorker>=10ms="+total);
    System.out.println("startInsideWall="+startIn+" overlapByJfrTimes="+overlapFile+" noTaskThread="+noTaskThread);
    System.out.println("maxStartLagMs="+maxStartLag+" maxEndOverrunMs="+maxEndOver);
    // task sample
    int shown=0;
    for(List<Task> v:byThread.values()) for(Task t:v){ if(shown++<12) System.out.println("TASK th="+t.thread()+" startMs="+t.startMs+" durNs="+t.durNs+" jfr="+t.jfrStart+".."+t.jfrEnd+" req="+t.req+" ep="+t.ep); }
    for(Map.Entry<String,Integer>c:cats.entrySet()) if(c.getKey().startsWith("all")||c.getKey().startsWith("no-")) System.out.println(c);
  }
  static String jt(RecordedEvent e){try{return e.getThread()==null?null:e.getThread().getJavaName();}catch(Throwable t){return null;}}
}