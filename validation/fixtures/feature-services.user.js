// ==UserScript==
// @name Pure services fixture
// @namespace pure.validation
// @match http://127.0.0.1/userscript-services-fixture.html*
// @run-at document-end
// @grant GM.xmlHttpRequest
// @grant GM.getValue
// @grant GM.setValues
// @grant GM.addValueChangeListener
// @grant GM.registerMenuCommand
// @grant GM.setClipboard
// ==/UserScript==
(async function() {
  const output=document.documentElement.dataset;
  const params=new URLSearchParams(location.search), caseId=params.get('case');
  await GM.addValueChangeListener('counter',(key,old,next,remote)=>{if(remote&&next===caseId)output.remote='yes';});
  await GM.registerMenuCommand('Copy services result',async()=>{
    try { await GM.setClipboard('Pure services '+caseId,'text'); output.clipboard='yes'; }
    catch(error){output.error=String(error);}
  });
  output.initial=String(await GM.getValue('counter',0)); output.ready='yes';
  const request={url:'http://localhost:8875/userscript-services-response.json',anonymous:true,responseType:'json'};
  addEventListener('contract-request',async()=>{
    try { const response=await GM.xmlHttpRequest(request); output.allowed=response.response.answer; }
    catch(error){if(/not allowed/.test(error.error))output.denied='yes';else output.error=String(error.error);}
  });
  addEventListener('contract-abort',async()=>{
    const response=GM.xmlHttpRequest({...request,url:'/userscript-services-response.json'});response.abort();
    try { await response; output.error='Aborted request resolved'; }
    catch(error){output.aborted=error.error;}
  });
  if(params.get('role')==='writer'){
    const response=await GM.xmlHttpRequest({url:'/userscript-services-response.json',anonymous:true,responseType:'json'});
    output.network=response.response.answer;
    if(params.get('cookiePort')){
      const redirect=await GM.xmlHttpRequest({url:'http://127.0.0.1:'+params.get('cookiePort')+'/services-'+caseId+'/start',responseType:'json'});
      output.redirectCookie=String(redirect.response.cookie);
    }
    await GM.setValues({counter:caseId,network:response.response.answer});output.saved='yes';
  }
})().catch(error=>{document.documentElement.dataset.error=String(error&&error.error||error);});
