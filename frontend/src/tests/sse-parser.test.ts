import { describe, expect, it } from 'vitest'
import { approvalPayload, runningCall, SseParser } from '@/types/agent'

describe('SseParser',()=>{
  it('keeps event names and supports split chunks',()=>{
    const parser=new SseParser()
    expect(parser.parse('event: phase\ndata: {"phase":"exec')).toEqual([])
    expect(parser.parse('uting","label":"执行中"}\n\nevent: token\ndata: {"content":"完成"}\n\n')).toEqual([
      {type:'phase',phase:'executing',label:'执行中'},
      {type:'token',content:'完成'}
    ])
  })
})

it('binds all decisions to the displayed interruption in action order', () => {
  const pending = { interrupt_type:'hitl_approval' as const, interrupt_id:'cp', actions:[
    {name:'order_submit', args:{id:7}}, {name:'order_submit', args:{id:8}}
  ] }
  expect(approvalPayload(pending, ['approve'])).toBeNull()
  expect(approvalPayload(pending, ['reject','approve'])).toEqual({
    interrupt_id:'cp', decisions:[{type:'reject'}, {type:'approve'}]
  })
})

it('matches concurrent calls by id even when tool names repeat', () => {
  const calls = ['first','second'].map(id => ({id,name:'order_get',args:'',status:'running' as const}))
  expect(runningCall(calls, {type:'tool_args',id:'first'})).toBe(calls[0])
  expect(runningCall(calls, {type:'tool_result',id:'unknown'})).toBeUndefined()
})
