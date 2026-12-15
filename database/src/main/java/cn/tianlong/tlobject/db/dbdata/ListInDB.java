package cn.tianlong.tlobject.db.dbdata;


import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.db.TLBaseDataUnit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;


public class ListInDB extends MapInDB {
    public ListInDB(String name, TLObjectFactory moduleFactory) {
        super(name, moduleFactory);
    }
    public ListInDB(String name, TLObjectFactory moduleFactory ,String tableName) {
        super(name, moduleFactory,tableName);
    }
    public ListInDB(String name, TLObjectFactory moduleFactory ,TLBaseDataUnit table) {
        super(name, moduleFactory,table);
    }
    public ListInDB(String name , TLObjectFactory moduleFactory , Long cacheExptime){
        super( name , moduleFactory,cacheExptime);

    }
    public ListInDB(String name , TLObjectFactory moduleFactory , Long cacheExptime,String tableName){
        super( name , moduleFactory,cacheExptime,tableName);

    }
    public synchronized boolean  add(Object value){
        // 不能拿 size() 当 key：remove(index) 后 size 会回退，新 key 会覆盖既有元素（数据丢失）。
        // 取现有数字 key 的最大值 + 1。整个 read-max-write 需串行，否则并发 add 会算到同一下标互相覆盖。
        int next = 0;
        Map<String, Object> dbmap = super.getAll();
        if (dbmap != null) {
            for (String key : dbmap.keySet()) {
                try {
                    int k = Integer.parseInt(key);
                    if (k >= next) next = k + 1;
                } catch (NumberFormatException ignored) { }
            }
        }
        String key =String.valueOf(next);
        return super.put(key,value);
    }
    public synchronized boolean  addAll(int index ,List list){
        int size =list.size();
        for(int i=0;i < size;i ++){
            Object value =list.get(i);
            String key =String.valueOf(index +i);
            boolean result= super.put(key,value);
            if(result ==false)
                return false ;
        }
        return true;
    }
    public Object get (int index){
        String key =String.valueOf(index);
        return super.get(key);
    }

    public synchronized Boolean remove(int index){
        String key =String.valueOf(index);
        Boolean removed = super.remove(key) ;
        if (removed == null || !removed)
            return removed;
        // 删除后把更高下标依次前移，保持 getList() 与 get(i) 都是紧凑 List 语义
        Map<String, Object> all = super.getAll();
        if (all != null) {
            List<Integer> higher = new ArrayList<>();
            for (String k : all.keySet()) {
                try {
                    int v = Integer.parseInt(k);
                    if (v > index) higher.add(v);
                } catch (NumberFormatException ignored) { }
            }
            higher.sort(Integer::compareTo);
            for (Integer k : higher) {
                Object val = all.get(String.valueOf(k));
                super.put(String.valueOf(k - 1), val);
                super.remove(String.valueOf(k));
            }
        }
        return removed;
    }
    @Override
    public  Boolean remove(String key){
        return false ;
    }
    @Override
    public boolean  put(String key,Object value){
        return false ;
    }
    @Override
    public HashMap<String,Object> getAll(){
        return null ;
    }
    @Override
    public boolean putAll(Map<String,Object> map){
        return false ;
    }
    @Override
    public boolean containsKey(String key){
        return false ;
    }
    public ArrayList getList(){
        Map<String,Object> dbmap =super.getAll() ;
        if(dbmap ==null)
            return null ;
        // 按下标数值排序输出：getAll 是写入序（dbid），删除后重写的元素会排到末尾，
        // 导致 getList().get(i) 与 get(i) 不一致
        ArrayList<String> keys = new ArrayList<>(dbmap.keySet());
        keys.sort((a, b) -> {
            try {
                return Integer.compare(Integer.parseInt(a), Integer.parseInt(b));
            } catch (NumberFormatException e) {
                return String.valueOf(a).compareTo(String.valueOf(b));
            }
        });
        ArrayList list = new ArrayList();
        for(String key : keys){
            list.add(dbmap.get(key));
        }
        return list ;
    }
}
