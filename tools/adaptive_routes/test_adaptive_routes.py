import copy,json,unittest
from ghostlink_adaptive_routes import build,build_individual,RouteError

def fixture():
    nodes={n:{'direct_address':'203.0.113.'+str(i+10),'direct_hysteria_port':24443,'failure_domain':'exit-'+n}
           for i,n in enumerate(['fi','pl','pl2','de','nl'])}
    rows=[{'id':n,'node':n,'mode':'moscow','label':'relay-'+n} for n in nodes]
    rows.insert(1,{'id':'fi-direct','node':'fi','mode':'direct','label':'direct-fi'})
    topology={'version':1,'probe_url':'https://probe.invalid/health','nodes':nodes,'rows':rows,
              'moscow':[{'id':'a','address':'192.0.2.1','failure_domain':'one-machine'},
                        {'id':'b','address':'198.51.100.1','failure_domain':'one-machine'}]}
    profiles=[]
    for node in nodes:
        for transport in ['tcp','xhttp']:
            ob={'tag':'proxy','protocol':'vless','settings':{'vnext':[{'address':'192.0.2.1','port':443,'users':[{'id':'test-credential','encryption':'none'}]}]},
                'streamSettings':{'network':transport,'security':'reality','realitySettings':{'serverName':node+'.invalid','publicKey':'fixture'}}}
            profiles.append({'remarks':node+' '+transport,'meta':{'routeNode':node,'sourceTag':transport+'-'+node,'pool':'reg'},
                'outbounds':[ob,{'tag':'direct','protocol':'freedom'},{'tag':'block','protocol':'blackhole'}],
                'routing':{'rules':[{'ip':['geoip:private'],'outboundTag':'direct'},{'network':'tcp,udp','outboundTag':'proxy'}]},
                'dns':{'queryStrategy':'UseIPv4'},'policy':{'levels':{'0':{'handshake':4}}}})
    tags=[p['meta']['sourceTag'] for p in profiles]
    auto={'remarks':'Auto','meta':{'routeAuto':True},'outbounds':[{'tag':t,'protocol':'freedom'} for t in tags]+[
        {'tag':'route-auto-lte','protocol':'loopback','settings':{'inboundTag':'route-auto-lte'}},
        {'tag':'wl-one','protocol':'freedom'},{'tag':'block','protocol':'blackhole'}],
        'routing':{'rules':[{'network':'tcp,udp','balancerTag':'auto-balancer'}],
                   'balancers':[{'tag':t,'selector':tags[:2],'fallbackTag':'route-auto-lte'} for t in ['auto-balancer','auto-speed','auto-game','auto-dns','auto-torrent']]},
        'burstObservatory':{'subjectSelector':tags+['wl-one']},'dns':{'queryStrategy':'UseIPv4'}}
    extra={'remarks':'LTE','meta':{'pool':'wl'},'outbounds':[]}
    return [auto,*profiles,extra],topology

class Routes(unittest.TestCase):
    def test_only_global_auto_is_balanced_manual_text_and_endpoint_remain(self):
        p,t=fixture();p[1]['meta']['sourceTag']='vision-fi'
        result=build_individual(p,t)
        self.assertTrue(result[0]['routing']['balancers'])
        self.assertTrue(all(not row.get('routing',{}).get('balancers') for row in result[1:]))
        self.assertEqual(result[1]['remarks'],'🇷🇺 🤝 fi tcp')
        self.assertEqual(result[1]['outbounds'],p[1]['outbounds'])
        direct=next(row for row in result if row.get('meta',{}).get('routeMode')=='direct')
        self.assertEqual(direct['outbounds'][0]['settings']['vnext'][0]['address'],t['nodes']['fi']['direct_address'])
    def test_exact_rows_and_unmodified_input(self):
        p,t=fixture();snapshot=copy.deepcopy(p);a=build(p,t)
        self.assertEqual(p,snapshot);self.assertEqual([x['remarks'] for x in a[:7]],['Auto','relay-fi','direct-fi','relay-pl','relay-pl2','relay-de','relay-nl'])
        self.assertEqual(a[-1],p[-1])
    def test_relay_and_direct_are_strictly_separate(self):
        p,t=fixture();a=build(p,t)
        for index,row in enumerate(t['rows'],1):
            c=a[index];addresses=[]
            for ob in c['outbounds']:
                for v in ob.get('settings',{}).get('vnext',[]):
                    addresses.append(v['address']);self.assertEqual(v['users'][0]['id'],'test-credential')
                    self.assertEqual(ob['streamSettings']['realitySettings']['serverName'],row['node']+'.invalid')
            self.assertEqual(set(addresses),{'192.0.2.1','198.51.100.1'} if row['mode']=='moscow' else {t['nodes']['fi']['direct_address']})
            self.assertEqual(c['routing']['balancers'][0]['fallbackTag'],'route-unavailable')
    def test_manual_policy_and_dns_preserved(self):
        p,t=fixture();a=build(p,t);c=a[1]
        self.assertEqual(c['dns'],p[1]['dns']);self.assertEqual(c['policy'],p[1]['policy'])
        self.assertEqual(c['routing']['rules'][0],p[1]['routing']['rules'][0])
        self.assertEqual(c['routing']['rules'][1]['balancerTag'],'route-choice')
    def test_auto_has_no_country_or_transport_preference(self):
        p,t=fixture();a=build(p,t)[0];bs={b['tag']:b for b in a['routing']['balancers']}
        for name in ['auto-balancer','auto-speed','auto-game','auto-dns']:
            self.assertEqual(len(bs[name]['selector']),22)
            self.assertEqual(bs[name]['fallbackTag'],'route-auto-lte')
        self.assertEqual(bs['auto-balancer']['strategy']['settings']['costs'],[])
        self.assertEqual(bs['auto-torrent']['fallbackTag'],'block')
        self.assertEqual(len(a['burstObservatory']['subjectSelector']),23)
    def test_endpoint_alias_rejected_but_shared_host_accepted(self):
        p,t=fixture();self.assertTrue(build(p,t));t['moscow'][1]['address']=t['moscow'][0]['address']
        with self.assertRaises(RouteError):build(p,t)
    def test_unbound_profiles_and_removed_exit_fail_explicitly(self):
        p,t=fixture();p[0]['meta'].pop('routeAuto')
        with self.assertRaises(RouteError):build(p,t)
        p,t=fixture();p=[x for x in p if x.get('meta',{}).get('routeNode')!='pl2']
        with self.assertRaises(RouteError):build(p,t)
    def test_one_withdrawn_moscow_front_keeps_other_front(self):
        p,t=fixture();t['moscow']=t['moscow'][:1];a=build(p,t)
        self.assertEqual(len(a[1]['routing']['balancers'][0]['selector']),2)
    def test_prefixes_do_not_match_other_routes(self):
        p,t=fixture();tags=[o['tag'] for o in build(p,t)[0]['outbounds'] if o['tag'].startswith('route-') and o['tag'].endswith('~')]
        self.assertTrue(all(not b.startswith(a) for a in tags for b in tags if a!=b))

if __name__=='__main__':unittest.main()
