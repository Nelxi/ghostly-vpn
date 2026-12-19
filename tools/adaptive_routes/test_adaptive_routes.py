import copy,json,unittest
from urllib.parse import parse_qs, unquote, urlsplit
from ghostlink_adaptive_routes import (build, build_individual, direct_profiles, direct_uri,
                                       direct_mihomo, rewrite_plain, RouteError)

FI = '\U0001f1eb\U0001f1ee'
RU = '\U0001f1f7\U0001f1fa'
HANDSHAKE = '\U0001f91d'

def fixture():
    nodes={n:{'direct_address':'203.0.113.'+str(i+10),'direct_port':8443,'direct_hysteria_port':24443,'failure_domain':'exit-'+n}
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
                'streamSettings':{'network':transport,'security':'reality','realitySettings':{'serverName':node+'.invalid','publicKey':'fixture','fingerprint':'chrome','shortId':'abcd'}}}
            if transport == 'tcp':
                ob['settings']['vnext'][0]['users'][0]['flow'] = 'xtls-rprx-vision'
            elif transport == 'xhttp':
                ob['streamSettings']['xhttpSettings'] = {'path':'/fi path','host':'fi-cdn.invalid','mode':'stream-one','extra':{'noGRPCHeader':True}}
            source = {'tcp':'vision','xhttp':'xh'}[transport] + '-' + node
            profiles.append({'remarks':node+' '+transport,'meta':{'routeNode':node,'sourceTag':source,'pool':'reg'},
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
        p,t=fixture()
        result=build_individual(p,t)
        self.assertTrue(result[0]['routing']['balancers'])
        self.assertTrue(all(not row.get('routing',{}).get('balancers') for row in result[1:]))
        self.assertEqual(result[1]['remarks'],f'{RU} {HANDSHAKE} fi tcp')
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


def four_transport_fixture():
    p, t = fixture()
    grpc = copy.deepcopy(p[1])
    grpc['meta']['sourceTag'] = 'fi-0'
    st = grpc['outbounds'][0]['streamSettings']
    st.update(network='grpc', grpcSettings={'serviceName':'fi/grpc','authority':'grpc.invalid','multiMode':True})
    grpc['outbounds'][0]['settings']['vnext'][0]['users'][0].pop('flow')
    hy2 = copy.deepcopy(p[1])
    hy2['meta']['sourceTag'] = 'hy2-0'
    hy2['outbounds'][0] = {
        'tag':'proxy','protocol':'hysteria','settings':{'address':'192.0.2.1','port':14443},
        'streamSettings':{'network':'hysteria','security':'tls',
                          'tlsSettings':{'serverName':'hy2.invalid','alpn':['h3'],'pinnedPeerCertSha256':['aa'*32]},
                          'hysteriaSettings':{'auth':'synthetic @+/ auth'},
                          'finalmask':{'udp':[{'type':'salamander','settings':{'password':'synthetic @obfs'}}]}}}
    return [*p[:-1], grpc, hy2, p[-1]], t


class DirectFormatTests(unittest.TestCase):
    def test_exact_verified_native_manual_and_auto(self):
        p,t=four_transport_fixture()
        snapshot=copy.deepcopy(p)
        built=build_individual(p,t)
        self.assertEqual(p,snapshot)
        self.assertEqual(sum(bool(x['meta'].get('routeAuto')) for x in built),1)
        manual=[x for x in built if x['meta'].get('routeMode') == 'direct']
        self.assertEqual([x['remarks'] for x in manual], [f'{FI} {x}' for x in ('Vision','XHTTP','Hysteria2','gRPC')])
        self.assertEqual(len([o for o in built[0]['outbounds'] if o['tag'].startswith('route-fi-direct-')]),4)
        for x in manual:
            self.assertEqual(x['remarks'], x['meta']['serverDescription'])
            self.assertFalse(x['routing'].get('balancers'))
            self.assertEqual(len([o for o in x['outbounds'] if o['tag']=='proxy']),1)
            source=next(y for y in p if y['meta'].get('sourceTag')==x['meta']['sourceTag'])
            expected=copy.deepcopy(source['outbounds'])
            outbound=expected[0]
            is_hy2=outbound['protocol']=='hysteria'
            endpoint=outbound['settings'] if is_hy2 else outbound['settings']['vnext'][0]
            endpoint.update(address=t['nodes']['fi']['direct_address'],port=24443 if is_hy2 else 8443)
            self.assertEqual(x['outbounds'],expected)

    def test_helper_uri_and_mihomo_all_transports(self):
        p,t=four_transport_fixture()
        exports={}
        for _, name, out in direct_profiles(p,t):
            uri=urlsplit(direct_uri(name,out))
            query=parse_qs(uri.query,keep_blank_values=True)
            clash=direct_mihomo(name,out)
            self.assertEqual(unquote(uri.fragment),name)
            self.assertEqual(clash['name'],name)
            self.assertEqual(uri.hostname,t['nodes']['fi']['direct_address'])
            self.assertEqual(clash['server'],uri.hostname)
            self.assertEqual(clash['port'],uri.port)
            self.assertFalse(clash['skip-cert-verify'])
            exports[name.split(' ',1)[1]]=(uri,query,clash)
        self.assertEqual(set(exports),{'Vision','XHTTP','gRPC','Hysteria2'})
        uri,q,c=exports['Vision']
        self.assertEqual((uri.scheme,uri.port,q['flow'],c['flow']),('vless',8443,['xtls-rprx-vision'],'xtls-rprx-vision'))
        self.assertEqual(c['reality-opts']['short-id'],'abcd')
        _,q,c=exports['XHTTP']
        self.assertEqual((q['path'],c['xhttp-opts']['path']),(['/fi path'],'/fi path'))
        self.assertEqual(json.loads(q['extra'][0]),{'noGRPCHeader':True})
        _,q,c=exports['gRPC']
        self.assertEqual((q['serviceName'], q['authority'], q['mode'], c['grpc-opts']['grpc-service-name']),
                         (['fi/grpc'],['grpc.invalid'],['multi'],'fi/grpc'))
        uri,q,c=exports['Hysteria2']
        self.assertEqual((uri.scheme,uri.port,unquote(uri.username),c['password']),('hysteria2',24443,'synthetic @+/ auth','synthetic @+/ auth'))
        self.assertEqual((q['insecure'],q['pinSHA256'],c['fingerprint']),(['0'],['aa'*32],'aa'*32))
        self.assertEqual((q['obfs-password'],c['obfs-password']),(['synthetic @obfs'],'synthetic @obfs'))

    def test_no_direct_from_missing_wrong_or_alias_credentials(self):
        p,t=four_transport_fixture()
        p[2]['outbounds'][0]['streamSettings']['security']='tls'
        p[-3]['outbounds'][0]['streamSettings']['network']='tcp'
        t['nodes']['fi'].pop('direct_hysteria_port')
        alias=copy.deepcopy(p[1]);alias['meta']['sourceTag']='torrent-fi'
        p.insert(2,alias)
        self.assertEqual([name for _,name,_ in direct_profiles(p,t)],[f'{FI} Vision'])
        built=build_individual(p,t)
        self.assertEqual([x['remarks'] for x in built if x['meta'].get('routeMode')=='direct'],[f'{FI} Vision'])
        self.assertEqual(len([o for o in built[0]['outbounds'] if o['tag'].startswith('route-fi-direct-')]),1)


    def test_native_decoration_cleanup_does_not_remove_existing_flags_or_words(self):
        p,t=four_transport_fixture()
        p[1]['remarks']=f'{RU} {HANDSHAKE} {FI} ⚡️ Vision - regular'
        p[-1]['remarks']=f'{chr(0x1f6e1)}{chr(0xfe0f)} {FI} LTE - reserve'
        p[-1]['meta']['serverDescription']=p[-1]['remarks']
        result=build_individual(p,t)
        self.assertEqual(result[1]['remarks'],f'{RU} {HANDSHAKE} {FI} Vision - regular')
        self.assertEqual(result[1]['remarks'],result[1]['meta']['serverDescription'])
        self.assertEqual(result[1]['outbounds'],p[1]['outbounds'])
        self.assertEqual(result[-1]['remarks'],f'{FI} LTE - reserve')
        self.assertEqual(result[-1]['remarks'],result[-1]['meta']['serverDescription'])

    def test_direct_candidates_require_a_direct_row_and_source_must_be_unique(self):
        p,t=four_transport_fixture()
        self.assertEqual(direct_profiles(p,{**t,'rows':[r for r in t['rows'] if r['mode']!='direct']}),[])
        with self.assertRaises(RouteError):
            direct_profiles([*p,copy.deepcopy(p[1])],t)

    def test_rewrite_existing_plain_fragment_does_not_change_connection(self):
        p,t=four_transport_fixture()
        endpoint='vless://synthetic@192.0.2.1:443?security=reality&type=xhttp&path=%2Fa'
        old=f'{endpoint}#%E2%9A%A1%EF%B8%8F%20%F0%9F%87%AB%F0%9F%87%AE%20XHTTP'
        result=rewrite_plain('#profile-title: synthetic\n'+old,direct_profiles(p,t),t)
        header,*added,existing=result.splitlines()
        self.assertEqual(header,'#profile-title: synthetic')
        self.assertEqual(existing.split('#')[0],endpoint)
        self.assertEqual(unquote(urlsplit(existing).fragment),f'{RU} {HANDSHAKE} {FI} XHTTP')
        self.assertEqual([unquote(urlsplit(line).fragment) for line in added],
                         [f'{FI} {x}' for x in ('Vision','XHTTP','Hysteria2','gRPC')])

if __name__=='__main__':unittest.main()
