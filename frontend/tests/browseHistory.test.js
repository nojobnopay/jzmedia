import test from 'node:test'
import assert from 'node:assert/strict'
import { browseKey, saveBrowse, readBrowse, browseReturn, clearBrowse, captureAnchor, restoreBrowsePosition,
  browseOrigin, browseSnapshot, browseTarget, followBrowseBack, rememberBrowseLink } from '../src/browseHistory.js'
import { applyLibs, resetLibState, switchMedia } from '../src/libraries.js'

test('wall history isolates type, media, filters and sorting but keeps all loaded pages',()=>{
 clearBrowse()
 const key=browseKey('/',2,'sort=year&order=asc&genre=Drama&offset=180&limit=60')
 assert.equal(key,browseKey('/',2,'genre=Drama&order=asc&sort=year&offset=0'))
 const snapshot={path:'/',mediaId:2,query:{genre:'Drama'},items:Array.from({length:240},(_,id)=>({id})),anchor:{id:'170',offset:-15},scrollTop:4115}
 saveBrowse(key,snapshot);snapshot.items.pop()
 assert.equal(readBrowse(key).items.length,240)
 for(const k of [browseKey('/tv',2,''),browseKey('/',3,'sort=year&order=asc&genre=Drama'),browseKey('/',2,'sort=year&order=desc&genre=Drama')])assert.equal(readBrowse(k),null)
 assert.deepEqual(browseReturn('/',2),{path:'/',query:{genre:'Drama'}})
 assert.deepEqual(browseReturn('/tv',3),{path:'/tv',query:{media:3}})
 for(let i=0;i<12;i++)saveBrowse('extra'+i,{path:'/',mediaId:2,query:{q:i}})
 assert.equal(readBrowse(key),null)
})

test('restore uses poster anchor after layout changes instead of stale pixel position',()=>{
 const els=[{dataset:{browseId:'1'},getBoundingClientRect:()=>({top:-180,bottom:-10})},{dataset:{browseId:'2'},getBoundingClientRect:()=>({top:440,bottom:700})}]
 const root={querySelectorAll:()=>els}
 assert.deepEqual(captureAnchor(root),{id:'2',offset:440})
 const oldWindow=globalThis.window,oldDocument=globalThis.document
 let target
 globalThis.document=root;globalThis.window={scrollY:100,scrollTo:opts=>target=opts}
 try{
  restoreBrowsePosition({anchor:{id:'2',offset:40},scrollTop:9999})
  assert.equal(target.top,500)
  restoreBrowsePosition({anchor:{id:'deleted',offset:0},scrollTop:123})
  assert.equal(target.top,123)
 }finally{globalThis.window=oldWindow;globalThis.document=oldDocument}
})

function navigation(t) {
  const previous = { history: globalThis.history, document: globalThis.document, window: globalThis.window }
  t.after(() => { Object.assign(globalThis, previous); clearBrowse(); resetLibState() })
  const history = globalThis.history = {
    state: { current: '/collections?media=7', position: 1 },
    replaceState(state) { this.state = state },
  }
  const card = { dataset: { browseId: '301' }, getBoundingClientRect: () => ({ top: -31, bottom: 90 }) }
  globalThis.document = { querySelectorAll: () => [card] }
  globalThis.window = { scrollY: 380 }
  function open(path, dataset, filters) {
    const link = browseTarget(path)
    rememberBrowseLink({ currentTarget: { dataset } }, path, filters)
    const entry = history.state
    history.state = { back: entry.current, current: path, ...link.state }
    return entry
  }
  return { history, open }
}

test('collection and member visits restore each parent entry without putting search state in browser history', t => {
  const { history, open } = navigation(t)
  const filters = { query: '沿途', draft: '山海', seriesOpen: true }
  const list = open('/c/301', { browseId: '301' }, filters)
  assert.equal(list.position, 1)
  assert.equal(browseOrigin('/c/301'), list.current)
  assert.equal(browseOrigin('/c/302'), null)
  const collection = open('/m/101', { browseId: '101' })
  assert.equal(browseOrigin('/m/101'), '/c/301')
  assert.equal(browseOrigin('/m/102'), null)
  assert.doesNotMatch(JSON.stringify([list, collection, history.state]), /沿途|山海/)
  assert.equal(browseSnapshot(), null)
  let back = 0
  const router = { back() { back++ } }
  const event = { preventDefault() { this.defaultPrevented = true } }
  followBrowseBack({ ...event, ctrlKey: true }, router, '/m/101')
  followBrowseBack(event, router, '/m/999')
  assert.equal(back, 0)
  followBrowseBack(event, router, '/m/101')
  assert.equal(back, 1)
  assert.equal(event.defaultPrevented, true)
  history.state = collection
  assert.deepEqual(browseSnapshot().focus, { poster: '101' })
  for (let id = 102; id <= 120; id++) history.state = open('/m/' + id, { browseId: String(id) })
  assert.deepEqual(browseSnapshot().focus, { poster: '120' })
  assert.equal(browseOrigin('/c/301'), list.current)
  history.state = list
  assert.deepEqual(browseSnapshot(), { ...filters, scrollTop: 380, anchor: { id: '301', offset: -31 }, focus: { poster: '301' } })
  history.state = { current: '/m/101', back: '/c/301' }
  assert.equal(browseOrigin('/m/101'), null)
})

test('a different library, a changed parent, and a cleared viewing session each invalidate navigation', t => {
  const { history, open } = navigation(t)
  const storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null, setItem() {} } })
  t.after(() => {
    if (storage) Object.defineProperty(globalThis, 'localStorage', storage)
    else delete globalThis.localStorage
  })
  applyLibs({ items: [{ id: 1, media_library_id: 7 }, { id: 2, media_library_id: 8 }], default_id: 1 })
  const list = open('/c/301', { browseFocus: 'topup-301' }, { query: '沿途' })
  history.state.back = '/'
  assert.equal(browseOrigin('/c/301'), null)
  history.state.back = list.current
  switchMedia(8)
  switchMedia(7)
  assert.equal(browseOrigin('/c/301'), null)
  history.state = list
  assert.equal(browseSnapshot(), null)
  const nextList = open('/c/301', { browseFocus: 'topup-301' })
  const detail = history.state
  history.state = nextList
  assert.deepEqual(browseSnapshot().focus, { entry: 'topup-301' })
  clearBrowse()
  assert.equal(browseSnapshot(), null)
  history.state = detail
  assert.equal(browseOrigin('/c/301'), null)
})
